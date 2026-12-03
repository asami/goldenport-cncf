package org.goldenport.cncf.config

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import io.circe.Json
import org.goldenport.Consequence
import org.goldenport.configuration.{ConfigurationOrigin, ConfigurationResolver, ConfigurationValue}
import org.goldenport.configuration.source.ConfigurationSource
import org.goldenport.observation.Descriptor
import org.goldenport.observation.Taxonomy
import org.goldenport.record.Record
import org.goldenport.schema.XSemiStructuredData
import org.scalatest.GivenWhenThen
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

/*
 * @since   Apr. 15, 2026
 *  version Jul.  2, 2026
 * @version Dec.  3, 2026
 * @author  ASAMI, Tomoharu
 */
final class RuntimeFileConfigLoaderSpec extends AnyWordSpec with Matchers with GivenWhenThen {
  "RuntimeFileConfigLoader" should {
    "resolve the same Record from HOCON, YAML, and hierarchical or dotted JSON" in {
      Given("four equivalent settings for an object-valued property")
      val key = "service.policy"
      val jsonfields = """{"amount":12.125,"emptyList":[],"emptyObject":{},"emptyText":"","enabled":true,
                         |"items":["府中",{"active":false}],"unset":null}""".stripMargin
      val fixtures = Vector(
        ".conf" -> s"service.policy = $jsonfields",
        ".yaml" ->
          """service:
            |  policy:
            |    amount: 12.125
            |    emptyList: []
            |    emptyObject: {}
            |    emptyText: ""
            |    enabled: true
            |    items: ["府中", {active: false}]
            |    unset: null
            |""".stripMargin,
        ".json" -> s"""{"service":{"policy":$jsonfields}}""",
        ".json" -> s"""{"service.policy":$jsonfields}"""
      )
      val expected = Json.obj(
        "amount" -> Json.fromBigDecimal(BigDecimal("12.125")),
        "emptyList" -> Json.arr(),
        "emptyObject" -> Json.obj(),
        "emptyText" -> Json.fromString(""),
        "enabled" -> Json.True,
        "items" -> Json.arr(Json.fromString("府中"), Json.obj("active" -> Json.False))
      )

      When("the generic resolver reads each property and its primitive descendants")
      val records = fixtures.map { case (suffix, content) =>
        _with_config(suffix, content) { path =>
          val resolved = _take(ConfigurationResolver.default.resolve(Seq(_home_source(path))))
          val record = _take(resolved.get[Record](key)).getOrElse(fail(s"Missing Record at $key"))

          Then("the raw null, missing key, primitive value, and untyped object retain their meaning")
          resolved.configuration.get(s"$key.unset") shouldBe Some(ConfigurationValue.NullValue)
          resolved.configuration.get(s"$key.absent") shouldBe None
          _take(resolved.get[Record](s"$key.absent")) shouldBe None
          _take(resolved.get[Boolean](s"$key.enabled")) shouldBe Some(true)
          val untyped = _take(resolved.get[Any](key)).collect { case values: Map[?, ?] => values }
          untyped.map(_.size) shouldBe Some(7)
          record
        }
      }

      Then("the canonical Records have the same structure and stable field order across formats")
      records.map(record => _take(XSemiStructuredData.toJson(record))) shouldBe Vector.fill(fixtures.size)(expected)
      records.distinct.size shouldBe 1
    }

    "reject a null element in a configuration Record array" in {
      Given("an object with a null element between two array entries")
      _with_config(".json", """{"service.policy":{"items":[1,null,2]}}""") { path =>
        val resolved = _take(ConfigurationResolver.default.resolve(Seq(_home_source(path))))

        When("the object is read as a Record")
        val result = resolved.get[Record]("service.policy")

        Then("the array cannot be read as a canonical Record attribute")
        _expect_invalid_record(result)
      }
    }

    "read the winning whole Record and retain its source trace" in {
      Given("home and project files with different object values for the same property")
      val key = "service.policy"
      _with_config(".conf", "service.policy { mode = home, homeOnly = true }") { home =>
        _with_config(".yaml", "service:\n  policy:\n    mode: project\n") { project =>
          val sources = Seq(
            _home_source(home),
            ConfigurationSource.File(
              ConfigurationOrigin.Project,
              project,
              ConfigurationSource.Rank.Project,
              new RuntimeFileConfigLoader
            )
          )

          When("the resolved property is read as a Record")
          val resolved = _take(ConfigurationResolver.default.resolve(sources))
          val record = _take(resolved.get[Record](key)).getOrElse(fail(s"Missing Record at $key"))

          Then("the project object replaces the whole home object and its origin is traceable")
          _take(XSemiStructuredData.toJson(record)) shouldBe Json.obj("mode" -> Json.fromString("project"))
          val trace = resolved.trace.get(key).getOrElse(fail(s"Missing trace at $key"))
          Some(trace.finalValue) shouldBe resolved.configuration.get(key)
          trace.origin shouldBe ConfigurationOrigin.Project
          trace.sourceType shouldBe Some("file")
          trace.sourceId shouldBe Some(project.toString)
          trace.history.map(_.sourceId) shouldBe List(Some(home.toString))
        }
      }
    }

    "reject higher-priority scalar and explicit null values for a Record property" in {
      Given("a valid home object and separate argument and file overrides for the same key")
      val key = "service.policy"
      _with_config(".conf", "service.policy { mode = home }") { home =>
        _with_config(".json", """{"service.policy":null}""") { project =>
          val arguments = ConfigurationSource.Args(Map(key -> "disabled"))
          val explicitnull = ConfigurationSource.File(
            ConfigurationOrigin.Project,
            project,
            ConfigurationSource.Rank.Project,
            new RuntimeFileConfigLoader
          )

          When("the argument override and explicit null override are resolved separately")
          val scalar = _take(ConfigurationResolver.default.resolve(Seq(_home_source(home), arguments)))
          val disabled = _take(ConfigurationResolver.default.resolve(Seq(_home_source(home), explicitnull)))

          Then("each winning value remains visible and invalid as a Record")
          _take(scalar.get[String](key)) shouldBe Some("disabled")
          scalar.trace.get(key).map(_.origin) shouldBe Some(ConfigurationOrigin.Arguments)
          disabled.configuration.get(key) shouldBe Some(ConfigurationValue.NullValue)
          disabled.trace.get(key).map(_.finalValue) shouldBe Some(ConfigurationValue.NullValue)
          _expect_invalid_record(scalar.get[Record](key))
          _expect_invalid_record(disabled.get[Record](key))
        }
      }
    }

    "load flat HOCON and key-value configuration files" in {
      val path = Files.createTempFile("cncf-runtime", ".conf")
      Files.writeString(path, "textus.web.descriptor = config/web-descriptor.yaml\n", StandardCharsets.UTF_8)

      val config = new RuntimeFileConfigLoader().load(path).toOption.get

      config.string("textus.web.descriptor") shouldBe Some("config/web-descriptor.yaml")
    }

    "load nested YAML configuration files" in {
      val path = Files.createTempFile("cncf-runtime", ".yaml")
      Files.writeString(
        path,
        """textus:
          |  web:
          |    descriptor: config/web-descriptor.yaml
          |""".stripMargin,
        StandardCharsets.UTF_8
      )

      val config = new RuntimeFileConfigLoader().load(path).toOption.get

      config.values.get("textus").isDefined shouldBe true
      config.values("textus").asInstanceOf[ConfigurationValue.ObjectValue]
        .values("web").asInstanceOf[ConfigurationValue.ObjectValue]
        .values("descriptor") shouldBe ConfigurationValue.StringValue("config/web-descriptor.yaml")
    }

    "load UTF-8 text values from YAML configuration files" in {
      val path = Files.createTempFile("cncf-runtime", ".yaml")
      Files.writeString(
        path,
        """scenario:
          |  title: 府中散歩
          |  start: 府中本町駅
          |  theme: 名所巡り
          |""".stripMargin,
        StandardCharsets.UTF_8
      )

      val config = new RuntimeFileConfigLoader().load(path).toOption.get

      config.string("scenario.title") shouldBe Some("府中散歩")
      config.string("scenario.start") shouldBe Some("府中本町駅")
      config.string("scenario.theme") shouldBe Some("名所巡り")
    }

    "load XML configuration files" in {
      val path = Files.createTempFile("cncf-runtime", ".xml")
      Files.writeString(
        path,
        """<config>
          |  <textus>
          |    <web>
          |      <descriptor>config/web-descriptor.yaml</descriptor>
          |    </web>
          |  </textus>
          |</config>
          |""".stripMargin,
        StandardCharsets.UTF_8
      )

      val config = new RuntimeFileConfigLoader().load(path).toOption.get

      config.string("textus.web.descriptor") shouldBe Some("config/web-descriptor.yaml")
    }

    "load properties configuration files as conf-compatible inputs" in {
      val path = Files.createTempFile("cncf-runtime", ".properties")
      Files.writeString(path, "textus.web.descriptor = config/web-descriptor.yaml\n", StandardCharsets.UTF_8)

      val config = new RuntimeFileConfigLoader().load(path).toOption.get

      config.string("textus.web.descriptor") shouldBe Some("config/web-descriptor.yaml")
    }

    "fail on scalar YAML roots because runtime configuration must be an object" in {
      val path = Files.createTempFile("cncf-runtime", ".yaml")
      Files.writeString(path, "plain-string\n", StandardCharsets.UTF_8)

      new RuntimeFileConfigLoader().load(path) match {
        case Consequence.Failure(c) =>
          c.observation.taxonomy shouldBe Taxonomy.resourceInvalid
          c.observation.cause.descriptor.facets.collect {
            case Descriptor.Facet.Properties(properties) => properties
          }.headOption.get should contain allOf (
            "fileType" -> "yaml",
            "path" -> path.toString
          )
        case other => fail(s"expected failure, got $other")
      }
    }
  }

  private def _home_source(path: Path): ConfigurationSource.File =
    ConfigurationSource.File(
      ConfigurationOrigin.Home,
      path,
      ConfigurationSource.Rank.Home,
      new RuntimeFileConfigLoader
    )

  private def _with_config[A](suffix: String, content: String)(use: Path => A): A = {
    val path = Files.createTempFile("cncf-runtime-record", suffix)
    try {
      Files.writeString(path, content, StandardCharsets.UTF_8)
      use(path)
    } finally {
      Files.deleteIfExists(path)
    }
  }

  private def _take[A](result: Consequence[A]): A = result match {
    case Consequence.Success(value) => value
    case Consequence.Failure(conclusion) => fail(conclusion.show)
  }

  private def _expect_invalid_record(result: Consequence[Option[Record]]): Unit = result match {
    case Consequence.Failure(conclusion) =>
      conclusion.observation.taxonomy shouldBe Taxonomy(Taxonomy.Category.Configuration, Taxonomy.Symptom.Invalid)
    case Consequence.Success(value) => fail(s"Expected invalid configuration, got $value")
  }
}
