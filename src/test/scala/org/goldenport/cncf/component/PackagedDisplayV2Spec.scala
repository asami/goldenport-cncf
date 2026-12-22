package org.goldenport.cncf.component

import io.circe.Json
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}
import java.util.jar.JarFile
import java.util.zip.{ZipEntry, ZipOutputStream}
import scala.jdk.CollectionConverters.*
import scala.util.Using
import org.goldenport.Consequence
import org.goldenport.cncf.component.testutil.CarArchiveFixture
import org.goldenport.cncf.component.repository.ComponentRepository
import org.goldenport.cncf.testutil.TestComponentFactory
import org.goldenport.cncf.config.RuntimeConfig
import org.goldenport.cncf.context.{Capability, ExecutionContext, Principal, PrincipalId, SecurityContext}
import org.goldenport.cncf.display.DisplayProjectionV2Admission
import org.goldenport.cncf.subsystem.{GenericSubsystemComponentBinding, GenericSubsystemDescriptor, GenericSubsystemFactory, Subsystem}
import org.goldenport.cncf.testutil.RuntimeBindingAdmissionFixture
import org.goldenport.cncf.validation.annotation.ValidationSpecification
import org.goldenport.configuration.{Configuration, ConfigurationTrace, ConfigurationValue, ResolvedConfiguration}
import org.goldenport.protocol.{Property, Request}
import org.goldenport.protocol.operation.OperationResponse
import org.scalatest.GivenWhenThen
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

@ValidationSpecification(declaration = classOf[DisplayProjectionV2Admission])
final class PackagedDisplayV2Spec extends AnyWordSpec with Matchers with GivenWhenThen {
  private val _id = ComponentId("org.example.DisplayFixture")
  private val _provider = "fixture.displayv2.FixtureProvider"
  private val _resource = "single-global-entity-ec1_6_textus_8_artscene_8_facility-0-stable"

  "A packaged Display v2 provider" should {
    "bootstrap and dispatch authorized list and detail requests through the subsystem" in {
      Given("a canonical CAR with a Display v2 declaration in the component's main JAR")
      _with_car(Some("2"), Some(_provider)) { car =>
        When("the subsystem loads the CAR and processes normal display-v2 requests")
        val subsystem = _start(car)
        try {
          val component = subsystem.components.find(_.componentId == _id).get
          component.getClass.getClassLoader shouldBe a[ComponentLocalFirstClassLoader]
          component.artifactMetadata.map(_.sourceType) shouldBe Some("car")

          val query = _request("query", "order-list")
          val read = _request("read", "order-detail", Some(_resource))
          val allowed = _caller("alice")
          val list = _json(subsystem.executeOperationResponseInContext(query, allowed).TAKE)
          val detail = _json(subsystem.executeOperationResponseInContext(read, allowed).TAKE)

          Then("the models preserve the same resource, amount and revision and the ordered detail keys")
          list.hcursor.get[String]("schema").toOption shouldBe Some("cncf.display-model.v2")
          detail.hcursor.get[Int]("version").toOption shouldBe Some(2)
          val item = list.hcursor.get[Vector[Json]]("items").toOption.get.head
          item.hcursor.downField("resource").focus shouldBe detail.hcursor.downField("resource").focus
          detail.hcursor.downField("resource").get[String]("revision").toOption shouldBe Some("2")
          detail.noSpaces should include("SO-001")
          val total = detail.hcursor.get[Vector[Json]]("fields").toOption.get.last.hcursor.downField("value")
          total.get[String]("type").toOption shouldBe Some("money")
          total.get[String]("amount").toOption shouldBe Some("4100")
          total.get[String]("currency").toOption shouldBe Some("JPY")
          val rows = detail.hcursor.downField("group").get[Vector[Json]]("rows").toOption.get
          rows.map(_.hcursor.downField("key").get[Int]("lineNumber").toOption.get) shouldBe Vector(1, 2)
          _read_count(component) shouldBe 2

          When("the same service receives callers lacking a required permission")
          val rejected = Vector(ExecutionContext.create(), _caller("no-grant", granted = false),
            _caller("no-operation", role = "other"), _caller("projection-denied"), _caller("field-denied"))
          rejected.foreach { caller =>
            subsystem.executeOperationResponseInContext(query, caller).isSuccess shouldBe false
            subsystem.executeOperationResponseInContext(read, caller).isSuccess shouldBe false
          }

          subsystem.executeOperationResponseInContext(query, _caller("alice", route = false)).isSuccess shouldBe false

          Then("the checks stop protected query invocation, and a row restriction excludes the resource")
          _read_count(component) shouldBe 2
          val hidden = _caller("row-denied")
          val filtered = _json(subsystem.executeOperationResponseInContext(query, hidden).TAKE)
          filtered.hcursor.get[Vector[Json]]("items").toOption shouldBe Some(Vector.empty)
          subsystem.executeOperationResponseInContext(read, hidden).isSuccess shouldBe false
          _json(subsystem.executeOperationResponseInContext(read, allowed).TAKE) shouldBe detail
        } finally subsystem.shutdown()
      }
    }

    "leave the loaded component unchanged when mixed bindings fail in either order" in {
      Given("both orders of a valid binding and a binding with an incompatible query type")
      Vector("fixture.displayv2.ValidFirstFixtureProvider", "fixture.displayv2.InvalidFirstFixtureProvider").foreach { provider =>
        _with_car(Some("2"), Some(provider)) { car =>
          val owner = TestComponentFactory.emptySubsystem("display-v2-atomic")
          try {
            val cache = Files.createDirectory(car.getParent.resolve("cache"))
            val params = ComponentCreate(owner, ComponentOrigin.Repository("component-file")).withManagedCacheRoot(cache)
            val repository = new ComponentRepository.ComponentFileRepository(car, params, ComponentRepository.resolvePackagePrefixes())
            val component = repository.discover().find(_.componentId == _id).get
            val protocol = component.protocol
            val services = component.services
            When("normal component bootstrap examines the loaded binding set")
            val result = new ComponentFactory().bootstrapC(component)
            Then("query admission fails and the same instance has its original services and protocol")
            result match {
              case Consequence.Failure(conclusion) => conclusion.display should include("DISPLAY_V2_QUERY_TYPE_MISMATCH")
              case Consequence.Success(_) => fail("mixed bindings were admitted")
            }
            component.protocol shouldBe protocol
            component.services shouldBe services
          } finally owner.shutdown()
        }
      }
    }

    "refuse missing, duplicate and incompatible declarations before exposing any Display v2 route" in {
      Given("the test classpath also contains the provider and the packaged component class")
      val invalid = Vector(
        (Some("2"), None),
        (Some("2"), Some(_provider + "\n" + _provider)),
        (Some("2"), Some("fixture.displayv2.FixtureComponent")),
        (Some("2"), Some("fixture.displayv2.WrongTypeFixtureProvider")),
        (Some("2"), Some("fixture.displayv2.DuplicateFixtureProvider")),
        (Some("3"), Some(_provider)))
      When("each CAR is bootstrapped using its own descriptor")
      val outcomes = invalid.map { case (abi, provider) =>
        _with_car(abi, provider) { car => Consequence(_start(car)) }
      }
      Then("admission fails with an attributable Display v2 diagnostic")
      outcomes.foreach { result =>
        result match {
          case org.goldenport.Consequence.Failure(conclusion) => conclusion.display.toLowerCase should include("display")
          case org.goldenport.Consequence.Success(system) =>
            system.shutdown()
            fail("invalid packaged Display v2 provider was admitted")
        }
      }
    }
  }

  private def _with_car[A](abi: Option[String], provider: Option[String])(run: Path => A): A = {
    val root = Files.createTempDirectory(Files.createDirectories(Paths.get("target", "display-v2-car")), "fixture-")
    try {
      val jar = root.resolve("main.jar")
      val classes = Paths.get(classOf[fixture.displayv2.FixtureFactory].getProtectionDomain.getCodeSource.getLocation.toURI)
      Using.resource(new ZipOutputStream(Files.newOutputStream(jar))) { out =>
        if (Files.isDirectory(classes)) {
          Using.resource(Files.walk(classes.resolve("fixture/displayv2"))) { paths =>
            paths.iterator.asScala.filter(Files.isRegularFile(_)).foreach { file =>
              out.putNextEntry(new ZipEntry(classes.relativize(file).toString.replace('\\', '/')))
              Files.copy(file, out)
              out.closeEntry()
            }
          }
        } else {
          Using.resource(new JarFile(classes.toFile)) { testjar =>
            testjar.entries().asScala.filter(entry => !entry.isDirectory &&
              entry.getName.startsWith("fixture/displayv2/")).foreach { entry =>
              out.putNextEntry(new ZipEntry(entry.getName))
              Using.resource(testjar.getInputStream(entry))(_.transferTo(out))
              out.closeEntry()
            }
          }
        }
        provider.foreach { name =>
          out.putNextEntry(new ZipEntry("META-INF/services/org.goldenport.cncf.display.DisplayV2Provider"))
          out.write((name + "\n").getBytes(StandardCharsets.UTF_8))
          out.closeEntry()
        }
      }
      val descriptor = root.resolve("component-descriptor.json")
      val extension = abi.map(value => Json.obj("displayV2Abi" -> Json.fromString(value))).getOrElse(Json.obj())
      Files.writeString(descriptor, Json.obj("schemaVersion" -> Json.fromInt(3), "extensions" -> extension,
        "component" -> Json.obj("namespace" -> Json.fromString("org.example"),
          "id" -> Json.fromString("DisplayFixture"), "version" -> Json.fromString("0.1.0"))).noSpaces)
      val car = root.resolve("display-fixture.car")
      CarArchiveFixture.write(car, Seq("component/main.jar" -> jar, "component-descriptor.json" -> descriptor))
      run(car)
    } finally {
      Using.resource(Files.walk(root)) { paths =>
        paths.sorted(java.util.Comparator.reverseOrder[Path]()).iterator.asScala.foreach(Files.deleteIfExists(_))
      }
    }
  }

  private def _caller(subject: String, granted: Boolean = true, role: String = "reader", route: Boolean = true): ExecutionContext = {
    val base = ExecutionContext.create(SecurityContext.Privilege.User)
    val security = base.security.copy(principal = new Principal {
      val id = PrincipalId(subject)
      val attributes = Map("authenticated" -> "true", "roles" -> role)
    }, capabilities = Option.when(granted)(Capability(s"service-grant:consumer:${_id.name}")).toSet ++
      Option.when(route)(Capability("route-read")).toSet)
    ExecutionContext.withSecurityContext(base, security)
  }

  private def _request(operation: String, screen: String, resource: Option[String] = None): Request = Request.of(
    component = _id.name, service = "display-v2", operation = operation,
    properties = List(Property("resourceType", "Order", None), Property("screenId", screen, None)) ++
      resource.map(value => Property("resourceId", value, None)))

  private def _json(response: OperationResponse): Json = response match {
    case OperationResponse.Json(value) => value
    case _ => fail("expected Display v2 JSON")
  }

  private def _read_count(component: Component): Int =
    component.getClass.getMethod("queryCount").invoke(component).asInstanceOf[Int]

  private def _start(car: Path): Subsystem = {
    val descriptor = GenericSubsystemDescriptor(path = car, subsystemName = "display-v2-fixture",
      componentBindings = Vector(GenericSubsystemComponentBinding(_id.name, version = Some("0.1.0"), componentId = Some(_id))))
    val configuration = ResolvedConfiguration(Configuration(Map(
      RuntimeConfig.componentFileKey -> ConfigurationValue.StringValue(car.toString))), ConfigurationTrace.empty)
    val created = GenericSubsystemFactory.default(descriptor, configuration = configuration)
    Subsystem.withStartupCleanup(created) { RuntimeBindingAdmissionFixture.admit(created) }
  }
}
