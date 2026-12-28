package org.goldenport.cncf.oauth

import java.net.{URI, URLDecoder}
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths, StandardOpenOption}
import java.nio.file.attribute.PosixFilePermissions
import java.time.{Clock, Instant, ZoneOffset}
import scala.jdk.CollectionConverters.*
import scala.util.Using
import cats.~>
import cats.syntax.all.*
import io.circe.{Json, parser}
import org.goldenport.{Conclusion, Consequence}
import org.goldenport.bag.Bag
import org.goldenport.cncf.component.{Component, ComponentCreate, ComponentDescriptor, ComponentId, ComponentInstanceId, ComponentInstanceMetadata, ComponentOrigin}
import org.goldenport.cncf.config.{ComponentParameterKey, SecretReference}
import org.goldenport.cncf.context.{ExecutionContext, Principal, PrincipalId, ScopeContext, SecurityContext, SecurityLevel, SubjectKind}
import org.goldenport.cncf.http.{HttpDriver, HttpExecutionAdmission, HttpExecutionGrant, HttpExecutionLimits, HttpExecutionMethod}
import org.goldenport.cncf.naming.NamingConventions
import org.goldenport.cncf.observability.ConclusionDisclosure
import org.goldenport.cncf.security.{SecurityAuthenticationProvenance, SecuritySubject}
import org.goldenport.cncf.subsystem.Subsystem
import org.goldenport.cncf.testutil.TestComponentFactory
import org.goldenport.cncf.unitofwork.{ExecUowM, UnitOfWork, UnitOfWorkEffectClass, UnitOfWorkInterpreter, UnitOfWorkOp, UnitOfWorkProgramPlanner}
import org.goldenport.datatype.{ContentType, MimeType}
import org.goldenport.http.{HttpResponse, HttpStatus}
import org.goldenport.protocol.{Property, Protocol}
import org.goldenport.record.Record
import org.goldenport.record.io.RecordEncoder
import org.scalacheck.{Gen, Prop, Test}
import org.scalatest.GivenWhenThen
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

/** Synthetic native executable specification; no provider or real credential is used. */
/**
  * @since   Nov. 27, 2026
  * @version Nov. 27, 2026
  */
final class GoogleGmailReadSpec extends AnyWordSpec with Matchers with GivenWhenThen {
  import GoogleGmailReadSpec.*

  "Managed Gmail read" should {
    "construct and plan every read as an inert External intent" in {
      Given("a native component with one synthetic saved grant")
      _with_root { root =>
        val fixture = new Harness(root)
        val before = Files.readAllBytes(fixture.file).toVector
        When("the public list, thread and original factories are constructed and passively planned")
        val programs = Vector(_list(), GoogleGmailRead.threadMetadata(_connection_id, "thread-1", 4096),
          GoogleGmailRead.messageOriginal(_connection_id, "message-1", 4096))
        val operations = programs.map(_intent)
        val plan = UnitOfWorkProgramPlanner.plan(operations ++ Vector(operations.head, operations.head))
        Then("all occurrences are External in original order without HTTP or credential mutation")
        plan.occurrences.map(_.effectClass) shouldBe Vector.fill(5)(UnitOfWorkEffectClass.External)
        plan.occurrences.map(_.operation) shouldBe operations ++ Vector(operations.head, operations.head)
        plan.occurrences.map(_.ordinal) shouldBe (0 until 5).toVector
        fixture.driver.requests shouldBe empty
        Files.readAllBytes(fixture.file).toVector shouldBe before
      }
    }

    "verify the exact mailbox before each permitted read with one credential and bounded fixed GETs" in {
      Given("a native bootstrapped Gmail connection and a profile differing only in mailbox case")
      _with_root { root =>
        val fixture = new Harness(root)
        fixture.driver.mailbox = _mailbox.toUpperCase(java.util.Locale.ROOT)
        When("the canonical interpreter lists a period and page, selects a thread and reads one original")
        val listed = fixture.run(_list(Some("next+/=token"))).TAKE
        val thread = fixture.run(GoogleGmailRead.threadMetadata(_connection_id, "thread-1", 4096)).TAKE
        val original = fixture.run(GoogleGmailRead.messageOriginal(_connection_id, "message-1", 4096)).TAKE
        val requests = fixture.driver.requests
        Then("each content GET is immediately preceded by the fixed profile and retains the exact closed selection")
        requests.map(_.method) shouldBe Vector.fill(6)("GET")
        requests.grouped(2).foreach { pair =>
          pair.head.path shouldBe _profile
          pair.foreach { request =>
            request.headers shouldBe Map("Authorization" -> s"Bearer ${_access}", "Accept" -> "application/json")
            request.properties should contain (Property("http.follow-redirects", "false", None))
            request.properties should contain (Property("http.max-response-bytes", if (request.path == _profile) "16384" else "4096", None))
          }
        }
        new URI(requests(1).path).getPath shouldBe "/gmail/v1/users/me/messages"
        _query(requests(1).path) shouldBe Vector("q" -> "after:1700000000 before:1700086400", "maxResults" -> "50",
          "includeSpamTrash" -> "true", "fields" -> "messages(id,threadId),nextPageToken", "pageToken" -> "next+/=token")
        new URI(requests(3).path).getPath shouldBe "/gmail/v1/users/me/threads/thread-1"
        _query(requests(3).path) should contain theSameElementsAs Vector("format" -> "metadata", "metadataHeaders" -> "From",
          "metadataHeaders" -> "To", "metadataHeaders" -> "Cc", "fields" -> "id,messages(id,threadId,internalDate,payload(headers))")
        new URI(requests(5).path).getPath shouldBe "/gmail/v1/users/me/messages/message-1"
        _query(requests(5).path) should contain theSameElementsAs Vector("format" -> "full", "fields" -> "id,threadId,internalDate,payload")
        Vector(listed, thread, original).foreach { response =>
          parser.parse(response.json).isRight shouldBe true
          response.toString should not include "synthetic-content-marker"
          response.toString should not include _mailbox
        }
        original.json should include ("synthetic-content-marker")
      }
    }

    "deny every wrong mailbox before any list, thread or original content request" in {
      Given("the configured mailbox and bounded generated foreign profile identities")
      _with_root { root =>
        val fixture = new Harness(root)
        val identifiers = Gen.choose(1, 999999).map(index => s"foreign-$index@example.invalid")
        When("generated wrong profiles reach each of the three public native read intents")
        val result = Test.check(Test.Parameters.default.withMinSuccessfulTests(100), Prop.forAll(identifiers) { mailbox =>
          fixture.driver.clear()
          fixture.driver.mailbox = mailbox
          val outcomes = Vector(_list(), GoogleGmailRead.threadMetadata(_connection_id, "thread-1", 4096),
            GoogleGmailRead.messageOriginal(_connection_id, "message-1", 4096)).map(fixture.run(_))
          outcomes.forall(!_.isSuccess) && fixture.driver.requests.map(_.path) == Vector.fill(3)(_profile)
        })
        Then("all generated identities fail and the driver sees only profile GETs")
        result.passed shouldBe true
        result.succeeded should be >= 100
        result.discarded shouldBe 0
      }
    }

    "refuse anonymous, untrusted, wrong owner and wrong connection requests before HTTP" in {
      Vector("anonymous", "untrusted", "owner", "connection").foreach { variant =>
        Given(s"a saved grant and a $variant native invocation")
        _with_root { root =>
          val fixture = new Harness(root)
          val context = fixture.context(ownerId = if (variant == "owner") "foreign-owner" else _owner,
            authentication = if (variant == "anonymous" || variant == "untrusted") variant else "provider")
          val program = if (variant == "connection") GoogleGmailRead.messageOriginal("foreign-connection", "message-1", 4096) else _list()
          When("the canonical interpreter enforces native connection authority")
          val outcome = fixture.run(program, context)
          Then("the read fails before profile or content and disclosures omit private material")
          outcome.isSuccess shouldBe false
          fixture.driver.requests shouldBe empty
          _disclosures(_failure(outcome)).foreach { output =>
            Vector(_mailbox, _access, _refresh, _owner, fixture.file.toString).foreach(marker => output should not include marker)
          }
        }
      }
    }

    "reject caller-shaped queries, paths and unbounded requests before any native HTTP" in {
      Given("invalid period, page, selector and byte-budget inputs")
      _with_root { root =>
        val fixture = new Harness(root)
        val programs = Vector(
          GoogleGmailRead.listMessages(_connection_id, -1, 1700086400L, 50, None, 4096),
          GoogleGmailRead.listMessages(_connection_id, 1700086400L, 1700000000L, 50, None, 4096),
          GoogleGmailRead.listMessages(_connection_id, 1, 2, 0, None, 4096),
          GoogleGmailRead.listMessages(_connection_id, 1, 2, 501, None, 4096),
          GoogleGmailRead.listMessages(_connection_id, 1, 2, 50, Some("bad\npage"), 4096),
          GoogleGmailRead.messageOriginal(_connection_id, "message-1?format=raw", 4096),
          GoogleGmailRead.threadMetadata(_connection_id, "../thread", 4096),
          GoogleGmailRead.messageOriginal(_connection_id, "message-1", 0),
          GoogleGmailRead.messageOriginal(_connection_id, "message-1", Long.MaxValue))
        When("each public invalid request is interpreted")
        val outcomes = programs.map(fixture.run(_))
        Then("all invalid requests fail before profile and content access")
        outcomes.foreach(_.isSuccess shouldBe false)
        fixture.driver.requests shouldBe empty
      }
    }

    "honor active HTTP admission before provider access" in {
      Given("a valid managed Gmail grant whose active component has no Gmail origin grant")
      _with_root { root =>
        val fixture = new Harness(root)
        When("the public list is interpreted under the restricted host grant")
        val outcome = fixture.run(_list(), fixture.context(origins = Vector("https://oauth2.googleapis.com")))
        Then("HTTP admission refuses the request before driver acquisition")
        outcome.isSuccess shouldBe false
        fixture.driver.requests shouldBe empty
      }
    }

    "reject malformed profiles and failed or malformed content without following or retrying" in {
      Vector("wrong-profile", "duplicate-profile", "redirect", "invalid-json", "oversized", "invalid-utf8").foreach { variant =>
        Given(s"a synthetic provider response with $variant data")
        _with_root { root =>
          val fixture = new Harness(root)
          variant match {
            case "wrong-profile" => fixture.driver.profile = Some(_json_response("{}"))
            case "duplicate-profile" => fixture.driver.profile = Some(_json_response(s"{\"emailAddress\":\"${_mailbox}\",\"emailAddress\":\"${_mailbox}\"}"))
            case "redirect" => fixture.driver.content = _json_response("{}", 302)
            case "invalid-json" => fixture.driver.content = _json_response("{synthetic-content-marker")
            case "oversized" => fixture.driver.content = _json_response("{\"value\":\"" + ("x" * 5000) + "\"}")
            case _ => fixture.driver.content = HttpResponse.Binary(HttpStatus.Ok,
              ContentType(MimeType("application/json"), None), Bag.binary(Array[Byte](0xc3.toByte, 0x28.toByte)))
          }
          When("the native list attempts the bounded profile and content protocol")
          val outcome = fixture.run(_list())
          Then("the malformed response fails and no retry or redirect target is requested")
          outcome.isSuccess shouldBe false
          fixture.driver.requests.size shouldBe (if (variant.endsWith("profile")) 1 else 2)
          fixture.driver.requests.head.path shouldBe _profile
          _disclosures(_failure(outcome)).foreach(output => output should not include "synthetic-content-marker")
        }
      }
    }

    "stop at token refresh when explicit scope is lost or the refresh grant is invalid" in {
      Vector("scope-loss", "invalid-grant").foreach { variant =>
        Given(s"an expired native Gmail credential receiving $variant on refresh")
        _with_root { root =>
          val fixture = new Harness(root, expired = true)
          val before = Files.readAllBytes(fixture.file).toVector
          fixture.driver.tokenResponse = if (variant == "scope-loss") _json_response(Json.obj(
            "access_token" -> Json.fromString("synthetic-rejected-access"), "token_type" -> Json.fromString("Bearer"),
            "expires_in" -> Json.fromInt(3600), "scope" -> Json.fromString("https://www.googleapis.com/auth/gmail.modify")).noSpaces)
            else _json_response("{\"error\":\"invalid_grant\",\"error_description\":\"synthetic-provider-secret\"}", 400)
          When("the canonical native list attempts to refresh its managed credential")
          val outcome = fixture.run(_list())
          Then("only the token POST occurs and the outer run aborts without profile, content or saved replacement")
          outcome.isSuccess shouldBe false
          fixture.driver.requests.map(_.method) shouldBe Vector("POST")
          fixture.driver.requests.map(_.path) shouldBe Vector(_token)
          Files.readAllBytes(fixture.file).toVector shouldBe before
          fixture.commits shouldBe 0
          fixture.aborts shouldBe 1
          _disclosures(_failure(outcome)).foreach { output =>
            Vector(_access, _refresh, _mailbox, "synthetic-rejected-access", "synthetic-provider-secret")
              .foreach(marker => output should not include marker)
          }
        }
      }
    }

    "verify the mailbox again after refresh before reading any content" in {
      Given("an expired native Gmail grant whose refreshed token resolves to a foreign mailbox")
      _with_root { root =>
        val fixture = new Harness(root, expired = true)
        fixture.driver.mailbox = "synthetic-foreign-mailbox@example.invalid"
        When("the canonical interpreter refreshes and resolves the current profile")
        val outcome = fixture.run(GoogleGmailRead.messageOriginal(_connection_id, "message-1", 4096))
        Then("the saved replacement reaches only profile and mailbox mismatch aborts the outer run")
        outcome.isSuccess shouldBe false
        fixture.driver.requests.map(_.method) shouldBe Vector("POST", "GET")
        fixture.driver.requests.map(_.path) shouldBe Vector(_token, _profile)
        fixture.driver.requests.last.headers shouldBe Map("Authorization" -> "Bearer synthetic-rotated-access", "Accept" -> "application/json")
        parser.parse(Files.readString(fixture.file)).toOption.get.hcursor.get[String]("accessToken").toOption shouldBe Some("synthetic-rotated-access")
        fixture.commits shouldBe 0
        fixture.aborts shouldBe 1
      }
    }

    "keep a failed refresh save uncertain and refuse subsequent Gmail reads" in {
      Given("an expired managed grant whose private file no longer meets the replacement contract")
      _with_root { root =>
        val fixture = new Harness(root, expired = true)
        val before = Files.readAllBytes(fixture.file).toVector
        Files.setPosixFilePermissions(fixture.file, PosixFilePermissions.fromString("r--------"))

        When("refresh succeeds but its new credential cannot be saved")
        fixture.run(_list()).isSuccess shouldBe false
        Files.readAllBytes(fixture.file).toVector shouldBe before
        Files.setPosixFilePermissions(fixture.file, PosixFilePermissions.fromString("rw-------"))
        val connection = fixture.component.asInstanceOf[OAuthConnectionRuntime].oauthConnection.get
        connection.statusC(fixture.context()).TAKE.state shouldBe OAuthConnectionState.Uncertain
        fixture.run(GoogleGmailRead.messageOriginal(_connection_id, "message-1", 4096)).isSuccess shouldBe false

        Then("neither attempt reads a profile or message and the admitted refresh POST is not repeated")
        fixture.driver.requests.map(_.path) shouldBe Vector(_token)
        fixture.commits shouldBe 0
        fixture.aborts shouldBe 2
      }
    }

    "refuse existing Drive and equivalent-name generic providers before any Gmail HTTP" in {
      Vector("google-drive", "generic").foreach { provider =>
        Given(s"a native managed credential bootstrapped from the $provider provider")
        _with_root { root =>
          val fixture = new Harness(root, provider = provider)
          When("a Gmail read is requested from the differently admitted connection")
          val outcome = fixture.run(_list())
          Then("provider provenance prevents both profile and content requests")
          outcome.isSuccess shouldBe false
          fixture.driver.requests shouldBe empty
          fixture.commits shouldBe 0
          fixture.aborts shouldBe 1
        }
      }
    }

    "refresh the saved credential before profile and retain the explicitly known read grant when scope is omitted" in {
      Given("an expired managed Gmail credential with the exact known read scope")
      _with_root { root =>
        val fixture = new Harness(root, expired = true)
        When("a list triggers a token refresh whose response omits scope")
        val response = fixture.run(_list()).TAKE
        Then("one token POST precedes profile and content using the newly saved access token")
        fixture.driver.requests.map(_.method) shouldBe Vector("POST", "GET", "GET")
        fixture.driver.requests.head.path shouldBe _token
        fixture.driver.requests.drop(1).foreach(_.headers shouldBe Map("Authorization" -> "Bearer synthetic-rotated-access", "Accept" -> "application/json"))
        fixture.driver.requests(1).path shouldBe _profile
        parser.parse(Files.readString(fixture.file)).toOption.get.hcursor.get[String]("accessToken").toOption shouldBe Some("synthetic-rotated-access")
        response.json should include ("synthetic-content-marker")
        fixture.commits shouldBe 1
        fixture.aborts shouldBe 0
      }
    }
  }
}

object GoogleGmailReadSpec {
  private val _component = ComponentId("org.example.GmailStudio")
  private val _instance = ComponentInstanceId(_component, "gmail-one")
  private val _connection_id = "synthetic-gmail"
  private val _owner = "synthetic-gmail-owner"
  private val _mailbox = "synthetic-mailbox@example.invalid"
  private val _access = "synthetic-gmail-access"
  private val _refresh = "synthetic-gmail-refresh"
  private val _scope = "https://www.googleapis.com/auth/gmail.readonly"
  private val _observed = Instant.parse("2026-10-21T00:00:00Z")
  private val _token = "https://oauth2.googleapis.com/token"
  private val _profile = "https://gmail.googleapis.com/gmail/v1/users/me/profile?fields=emailAddress"
  private val _origins = Vector("https://oauth2.googleapis.com", "https://gmail.googleapis.com")
  private val _directory_attribute = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))

  private final class NativeComponent extends OAuthConnectionRuntime
  private final class NativeFactory extends Component.Factory {
    override def initializationParameterDeclarations: Vector[ComponentParameterKey[?]] = Vector(OAuthConnectionRuntime.configurationKey)
    protected def create_Component(params: ComponentCreate): Component = new NativeComponent
    protected def create_Core(params: ComponentCreate, comp: Component): Component.Core =
      Component.Core.create(_component.name, _component, ComponentInstanceId.default(_component), Protocol.empty, this)
  }
  private final class Request(val method: String, val path: String, val headers: Map[String, String], val properties: Vector[Property]) {
    override def toString: String = "Request(<redacted>)"
  }
  private final class Driver extends HttpDriver {
    private var _requests = Vector.empty[Request]
    var mailbox: String = _mailbox
    var profile: Option[HttpResponse] = None
    var tokenResponse: HttpResponse = _json_response("{\"access_token\":\"synthetic-rotated-access\",\"token_type\":\"Bearer\",\"expires_in\":3600}")
    var content: HttpResponse = _json_response("{\"id\":\"synthetic-content-marker\"}")
    def requests: Vector[Request] = _requests
    def clear(): Unit = { _requests = Vector.empty }
    def get(path: String, headers: Map[String, String], properties: Vector[Property]): HttpResponse = {
      _requests = _requests :+ new Request("GET", path, headers, properties)
      if (path == _profile) profile.getOrElse(_json_response(Json.obj("emailAddress" -> Json.fromString(mailbox)).noSpaces))
      else content
    }
    def post(path: String, body: Option[String], headers: Map[String, String], properties: Vector[Property]): HttpResponse = {
      _requests = _requests :+ new Request("POST", path, headers, properties)
      tokenResponse
    }
    def put(path: String, body: Option[String], headers: Map[String, String], properties: Vector[Property]): HttpResponse =
      throw new AssertionError("Gmail read never uses PUT")
  }
  private final class Harness(root: Path, expired: Boolean = false, provider: String = "google-gmail") {
    val file: Path = root.resolve("grant.json")
    val source: Path = _write(root.resolve("operator.json"), _document(root, provider).noSpaces)
    private val _configuration = OAuthConnectionConfiguration.loadC(SecretReference.fromConfiguration(source.toUri.toString).TAKE,
      _component, _instance).TAKE
    _configuration._store.saveC(_configuration._client._restore_credential_c(_access, Some(_refresh), Vector(_scope),
      _observed.plusSeconds(if (expired) -1 else 600)).TAKE).TAKE
    private val _owner_subsystem: Subsystem = TestComponentFactory.emptySubsystem("gmail-owner")
    private val _descriptor = ComponentDescriptor(name = Some(_component.name), componentName = Some(_component.name),
      version = Some("0.1.0"), schemaVersion = Some(3), componentId = Some(_component))
    val component: Component = new NativeFactory().createPrimaryC(ComponentCreate(_owner_subsystem, ComponentOrigin.Builtin, Vector(_descriptor))
      .withInstanceMetadata(ComponentInstanceMetadata(_component.name, _instance.instance,
        Map(OAuthConnectionRuntime.configurationKey.name -> source.toUri.toString), componentId = Some(_component)))).TAKE
    _owner_subsystem.add(component)
    val driver: Driver = new Driver
    private var _commits = 0
    private var _aborts = 0
    def commits: Int = _commits
    def aborts: Int = _aborts
    def context(ownerId: String = _owner, authentication: String = "provider", origins: Vector[String] = _origins): ExecutionContext = {
      val security = SecurityContext(new Principal {
        val id: PrincipalId = PrincipalId(ownerId)
        val attributes: Map[String, String] = if (authentication == "anonymous") Map("anonymous" -> "true")
          else Map("authenticated" -> "true", SecuritySubject.AuthenticationProvenanceAttribute -> SecuritySubject.ProviderAuthenticationProvenance)
      }, Set.empty, SecurityLevel("user"), if (authentication == "anonymous") SubjectKind.Anonymous else SubjectKind.User)
      if (authentication == "provider") SecurityAuthenticationProvenance.providerAuthenticated(security)
      val base = ExecutionContext.withSecurityContext(ExecutionContext.create(Clock.fixed(_observed, ZoneOffset.UTC)), security)
      val admission = HttpExecutionAdmission.fromRuntimeC("https://gmail.googleapis.com/", HttpExecutionLimits(1000, 1000, 1048576),
        Map(_component -> HttpExecutionGrant(origins, Set(HttpExecutionMethod.Get, HttpExecutionMethod.Post)))).TAKE
      component.withScopeContext(ScopeContext.Instance(base.cncfCore.scope.core.copy(httpExecutionAdmissionOption = Some(admission))))
      base.withScope(component.scopeContext)
    }
    def run[A](program: ExecUowM[A]): Consequence[A] = run(program, context())
    def run[A](program: ExecUowM[A], context: ExecutionContext): Consequence[A] = {
      val uow = new UnitOfWork(context) {
        override def httpDriver: HttpDriver = driver
        override def commit() = { _commits += 1; super.commit() }
        override def abort() = { _aborts += 1; super.abort() }
      }
      new UnitOfWorkInterpreter(uow).run(program)
    }
  }
  private def _list(token: Option[String] = None): ExecUowM[GoogleGmailRead.Response] =
    GoogleGmailRead.listMessages(_connection_id, 1700000000L, 1700086400L, 50, token, 4096)
  private def _intent(program: ExecUowM[GoogleGmailRead.Response]): UnitOfWorkOp[?] = {
    type Capture[A] = Either[UnitOfWorkOp[?], A]
    val capture = new (UnitOfWorkOp ~> Capture) {
      def apply[A](operation: UnitOfWorkOp[A]): Capture[A] = Left(operation)
    }
    program.value.foldMap(capture).left.toOption.get
  }
  private def _query(uri: String): Vector[(String, String)] = new URI(uri).getRawQuery.split("&").toVector.map { part =>
    val pair = part.split("=", 2)
    URLDecoder.decode(pair(0), StandardCharsets.UTF_8) -> URLDecoder.decode(pair(1), StandardCharsets.UTF_8)
  }
  private def _document(root: Path, provider: String): Json = {
    val document = Json.obj("schema" -> Json.fromString("cncf.oauth-connection/1"),
    "connectionId" -> Json.fromString(_connection_id), "ownerId" -> Json.fromString(_owner), "provider" -> Json.fromString("google-gmail"),
    "gmailMailbox" -> Json.fromString(_mailbox), "clientId" -> Json.fromString("synthetic-gmail-client"),
    "clientSecret" -> Json.fromString("synthetic-gmail-secret"), "redirectUri" -> Json.fromString(
      s"http://127.0.0.1:8123/web/${NamingConventions.toNormalizedSegment(_component.localId.value())}/connections/${_connection_id}/callback"),
    "scopes" -> Json.arr(Json.fromString(_scope)), "credentialFile" -> Json.fromString(root.resolve("grant.json").toString),
    "returnPath" -> Json.fromString("/web/gmail-studio/home"))
    if (provider == "google-gmail") document
    else document.mapObject(_.remove("gmailMailbox").add("provider", if (provider == "generic") Json.obj(
      "name" -> Json.fromString("google-gmail"), "authorizationEndpoint" -> Json.fromString("https://accounts.google.com/o/oauth2/v2/auth"),
      "tokenEndpoint" -> Json.fromString(_token)) else Json.fromString(provider)))
  }
  private def _json_response(text: String, code: Int = 200): HttpResponse = HttpResponse.Text(
    HttpStatus.fromInt(code).getOrElse(HttpStatus.InternalServerError), ContentType(MimeType("application/json"), Some(StandardCharsets.UTF_8)),
    Bag.text(text, StandardCharsets.UTF_8), Record.empty)
  private def _failure(outcome: Consequence[?]): Conclusion = outcome match {
    case Consequence.Failure(conclusion) => conclusion
    case _ => throw new AssertionError("Expected a structured Gmail read failure")
  }
  private def _disclosures(conclusion: Conclusion): Vector[String] = Vector(
    ConclusionDisclosure.http(conclusion, ConclusionDisclosure.Detail.Standard),
    ConclusionDisclosure.http(conclusion, ConclusionDisclosure.Detail.Full), ConclusionDisclosure.log(conclusion)).map(RecordEncoder.json)
  private def _write(file: Path, text: String): Path = {
    Files.write(file, text.getBytes(StandardCharsets.UTF_8), StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)
    Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"))
    file
  }
  private def _with_root[A](body: Path => A): A = {
    val base = Files.createDirectories(Paths.get("target", "google-gmail-read-spec")).toRealPath()
    val root = Files.createTempDirectory(base, "gmail-", _directory_attribute).toRealPath()
    try body(root) finally {
      Using.resource(Files.walk(root)) { stream =>
        stream.iterator().asScala.toVector.sortBy(_.getNameCount).reverse.foreach(path => Files.deleteIfExists(path))
      }
    }
  }
}
