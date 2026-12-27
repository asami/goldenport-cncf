package org.goldenport.cncf.http
import cats.effect.IO
import cats.effect.std.Queue
import cats.effect.unsafe.implicits.global
import cats.syntax.all.*
import java.security.MessageDigest
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}
import java.time.Instant
import java.util.UUID
import scala.concurrent.duration.*
import scala.collection.concurrent.TrieMap
import scala.jdk.CollectionConverters.*
import scala.util.Using
import fs2.Pipe
import fs2.Stream
import com.comcast.ip4s.Port
import io.circe.Json
import io.circe.parser.parse
import org.http4s.{HttpRoutes, MediaType, Method, Request as HRequest, Response as HResponse, ResponseCookie, SameSite, Status as HStatus, Uri}
import org.http4s.Header
import org.http4s.ember.server.EmberServerBuilder
import org.http4s.headers.{`Content-Type`, Location}
import org.http4s.Charset
import org.http4s.syntax.all.*
import org.http4s.dsl.io.*
import org.http4s.multipart.Multipart
import org.http4s.server.websocket.WebSocketBuilder2
import org.http4s.websocket.WebSocketFrame
import org.typelevel.ci.CIString
import org.goldenport.record.{Record, RecordFormat, RecordKeyNaming}
import org.goldenport.record.io.{RecordEncoder, RecordExportEncoder}
import org.goldenport.{Conclusion, Consequence}
import org.goldenport.http.{HttpContext, HttpPath, HttpRequest, HttpResponse, HttpStatus}
import org.goldenport.cncf.component.builtin.BuiltinComponentIdentity
import org.goldenport.cncf.component.builtin.auth.AuthComponent
import org.goldenport.cncf.component.{ComponentId, ComponentIdentityCompatibilityAdapter, ComponentIdentityCompatibilityObserver}
import org.goldenport.cncf.context.{ExecutionContext, Principal, PrincipalId, RuntimeContext, ScopeContext, ScopeKind, SecurityContext, SecurityLevel, SubjectKind}
import org.goldenport.cncf.config.{OperationMode, RuntimeConfig, RuntimeOperationSecurityPolicy}
import org.goldenport.cncf.subsystem.{GenericSubsystemDescriptor, SubsystemCurrentUserEvidence}
import org.goldenport.cncf.blob.{BlobKind, BlobPayloadSupport, BlobRepository, BlobStoreFactory, BlobStorageRef}
import org.goldenport.cncf.entity.{
  EntityMutationAdapterDefaults,
  EntityRevisionTransport
}
import org.goldenport.cncf.naming.{NamingConventions, PropertyValueResolver}
import org.goldenport.cncf.job.{JobExperienceQuery, JobExperienceQueryCodec, JobExperienceScope, JobExperienceService, JobId, JobInput, JobInputRetentionPolicy, JobQueryReadModel, JobStatus}
import org.goldenport.cncf.usernotification.UserNotificationInboxRuntime
import org.goldenport.cncf.observability.{ConclusionDiagnostics, ConclusionDisclosure, DiagnosticPayloadReferenceCodec, DslChokepointContext, DslChokepointPhase, DslChokepointRunner}
import org.goldenport.cncf.operation.OperationConfidentiality
import org.goldenport.cncf.mcp.{McpJsonRpcAdapter, McpJsonRpcOutcome}
import org.goldenport.cncf.openapi.OpenApiProjector
import org.goldenport.cncf.security.{AuthenticationRequest, IngressSecurityResolver, SecurityAuthenticationProvenance, SessionId}
import org.goldenport.cncf.protocol.HttpFailureTransportMetadata
import org.goldenport.protocol.spec.OperationDefinition
import org.goldenport.bag.{Bag, BinaryBag}
import org.goldenport.datatype.{ContentType, MimeBody, MimeType}
import org.goldenport.observation.{Cause, Descriptor}
import org.simplemodeling.model.datatype.{EntityId, EntityRevision}

/*
 * @since   Jan.  7, 2026
 *  version Jan. 21, 2026
 *  version Mar. 29, 2026
 *  version Apr. 30, 2026
 *  version May. 25, 2026
 *  version May. 30, 2026
 *  version Jun. 19, 2026
 *  version Aug. 14, 2026
 *  version Aug. 15, 2026
 *  version Sep. 29, 2026
 *  version Oct. 20, 2026
 *  version Oct. 21, 2026
 * @version Nov.  6, 2026
 * @author  ASAMI, Tomoharu
 */
final class Http4sHttpServer(
  engine: HttpExecutionEngine,
  port: Int = Http4sHttpServer.defaultPort,
  operationDispatcherOption: Option[WebOperationDispatcher] = None
) extends HttpServer(engine) {
  private var _endpoint = ServerEndpointPolicy.Endpoint(ServerEndpointPolicy.DEFAULT_HOST, port)
  private val _form_continuations = TrieMap.empty[String, Http4sHttpServer.FormContinuation]
  private val _application_job_seen_at = TrieMap.empty[(String, String), Instant]
  private val _operation_dispatcher =
    operationDispatcherOption.getOrElse(WebOperationDispatcher.create(engine))
  private val _mcp = new McpJsonRpcAdapter(engine.runtimeSubsystem)
  private val _runtime_config = RuntimeConfig.from(engine.runtimeSubsystem.configuration)
  private val _operation_security_policy = engine.runtimeSubsystem.runtimeOperationSecurityPolicyC.getOrElse(
    throw new IllegalStateException("runtime operation security policy bindings have not been admitted")
  )
  private val _oauth_connections = new OAuthConnectionHttp(
    app => _component(app),
    (req, component) => _request_execution_context(req, Some(component.componentId.name)),
    component => _oauth_callback_context(component),
    _operation_mode
  )
  private val _static_form_app_renderer =
    new StaticFormAppRenderer(_runtime_config.staticFormAppRendererConfig)
  private val _job_experience_service = new JobExperienceService(engine.runtimeSubsystem.jobEngine, Some(_operation_security_policy))
  private final case class WebTemplateComposition(
    html: String,
    appliedlayout: Boolean
  )
  private final case class WebCsrfContext(
    token: String,
    responsecookie: Option[StaticFormAppRenderer.PageCookie]
  )
  private enum WebTemplatePartScope {
    case Default
    case ComponentContent
    case SubsystemShell
  }

  def start(args: Array[String] = Array.empty): Unit = {
    val _ = args
    _server().unsafeRunSync()
  }

  private def _server(): IO[Unit] = {
    val scope = ScopeContext(
      kind = ScopeKind.Subsystem,
      name = "cncf",
      parent = None,
      observabilitycontext = ExecutionContext.create().observability
    )
    scope.observe_infoC(
      message = "started",
      attributes = Record.create(
        Vector(
          "kind" -> scope.kind.toString,
          "name" -> scope.name
        )
      )
    )
    EmberServerBuilder
      .default[IO]
      .withHost(_endpoint.host)
      .withPort(Port.fromInt(_endpoint.port).get)
      .withHttpWebSocketApp(wsb => routes(wsb).orNotFound)
      .build
      .use { server =>
        val actualhost = server.address.getHostString
        val actualport = server.address.getPort
        // Block forever to keep server mode alive.
        IO(Http4sHttpServer._publish_bound_urls(actualhost, actualport, engine.webDescriptor, engine.runtimeSubsystem.descriptor, _web_application_component_owner)) *>
          IO.println(s"HTTP server started at $actualhost:$actualport.") *>
          IO.never
      }
      .guarantee(IO(Http4sHttpServer._clear_bound_base_url()))
  }

  private[http] def routes(wsb: WebSocketBuilder2[IO]): HttpRoutes[IO] =
    _oauth_connections.routes <+> _routes(wsb, None)

  private def _routes(wsb: WebSocketBuilder2[IO], originalmethod: Option[Method]): HttpRoutes[IO] = HttpRoutes.of[IO] {
      case req if req.method == Method.HEAD =>
        if (_is_head_excluded_request(req))
          IO.pure(_head_response(HResponse[IO](HStatus.NotFound)))
        else
          _routes(wsb, Some(req.method)).orNotFound.run(req.withMethod(Method.GET)).map(_head_response)
      case req if _is_root_request(req) =>
        IO.pure(_temporary_redirect(_redirect_target_with_query(req, "/web")))
      case GET -> Root / "mcp" =>
        _mcp_websocket(wsb, _mcp)
      case req @ POST -> Root / "mcp" =>
        _mcp_json_rpc(req, _mcp)
      case GET -> Root / "favicon.ico" =>
        _favicon()
      case GET -> Root / "web" / "favicon.ico" =>
        _favicon()
      case GET -> Root / "web" / "assets" / "bootstrap.min.css" =>
        _bootstrap_css()
      case GET -> Root / "web" / "assets" / "bootstrap.bundle.min.js" =>
        _bootstrap_bundle_js()
      case GET -> Root / "web" / "assets" / "textus-widgets.css" =>
        _textus_widgets_css()
      case GET -> Root / "web" / "assets" / "textus-widgets.js" =>
        _textus_widgets_js()
      case GET -> Root / "web" / "assets" / "textus-bootstrap-material.css" =>
        _textus_bootstrap_material_css()
      case GET -> Root / "web" / "assets" / "textus-material-icons.css" =>
        _textus_material_icons_css()
      case GET -> Root / "web" / "assets" / "textus-material-icons.svg" =>
        _textus_material_icons_svg()
      case GET -> Root / "web" / "assets" / "textus-calltree.js" =>
        _textus_calltree_js()
      case GET -> Root / "web" / "assets" / "textus-form-debug.js" =>
        _textus_form_debug_js()
      case req @ GET -> _ if _web_global_asset_path(req).nonEmpty =>
        _web_global_asset(_web_global_asset_path(req).get)
      case req @ GET -> Root / "web" / "blob" / "content" / id =>
        _blob_content(req, id)
      case req @ GET -> Root / "openapi.json" =>
        if (_is_production_operation_mode) _document_unavailable_in_production("System help")
        else if (_is_web_authorized("system", "help", "openapi", Some(req), Some("admin.system.document"))) _system_manual_openapi()
        else _forbidden_web(req, Some("system"), Some("help"), Some("openapi"))
      case req @ GET -> Root / "web" / "system" / "dashboard" =>
        if (_is_web_authorized("system", "dashboard", "index", Some(req), Some("admin.system.dashboard"))) _subsystem_dashboard() else _forbidden_web(req, Some("system"), Some("dashboard"), Some("index"))
      case req @ GET -> Root / "web" / "system" / "dashboard" / "state" =>
        if (_is_web_authorized("system", "dashboard", "state", Some(req), Some("admin.system.dashboard"))) _dashboard_state(None) else _forbidden_web(req, Some("system"), Some("dashboard"), Some("state"))
      case req @ GET -> Root / "web" / "system" / "performance" =>
        if (_is_web_authorized("system", "performance", "index", Some(req), Some("admin.system.performance"))) _system_performance() else _forbidden_web(req, Some("system"), Some("performance"), Some("index"))
      case req @ GET -> Root / "web" / "system" / "document" =>
        if (_is_production_operation_mode) _document_unavailable_in_production("System documents")
        else if (_is_web_authorized("system", "document", "index", Some(req), Some("admin.system.document"))) _system_document()
        else _forbidden_web(req, Some("system"), Some("document"), Some("index"))
      case req @ GET -> Root / "web" / "system" / "document" / "specification" =>
        if (_is_production_operation_mode) _document_unavailable_in_production("System help")
        else if (_is_web_authorized("system", "document", "specification", Some(req), Some("admin.system.document"))) _system_manual()
        else _forbidden_web(req, Some("system"), Some("document"), Some("specification"))
      case req @ GET -> Root / "web" / "system" / "document" / "specification" / "openapi.json" =>
        if (_is_production_operation_mode) _document_unavailable_in_production("System help")
        else if (_is_web_authorized("system", "document", "openapi", Some(req), Some("admin.system.document"))) _system_manual_openapi()
        else _forbidden_web(req, Some("system"), Some("document"), Some("openapi"))
      case req @ GET -> Root / "help" =>
        if (_is_production_operation_mode) _document_unavailable_in_production("System help")
        else if (_is_web_authorized("system", "help", "index", Some(req), Some("admin.system.document"))) _system_manual()
        else _forbidden_web(req, Some("system"), Some("help"), Some("index"))
      case req @ GET -> Root / "help" / "system" =>
        if (_is_production_operation_mode) _document_unavailable_in_production("System help")
        else if (_is_web_authorized("system", "help", "system", Some(req), Some("admin.system.document"))) _system_manual()
        else _forbidden_web(req, Some("system"), Some("help"), Some("system"))
      case req @ GET -> Root / "help" / "system" / "openapi.json" =>
        if (_is_production_operation_mode) _document_unavailable_in_production("System help")
        else if (_is_web_authorized("system", "help", "openapi", Some(req), Some("admin.system.document"))) _system_manual_openapi()
        else _forbidden_web(req, Some("system"), Some("help"), Some("openapi"))
      case GET -> Root / "help" / app =>
        if (_is_production_operation_mode) _document_unavailable_in_production("Component help")
        else _component_manual(app)
      case GET -> Root / "help" / app / service =>
        if (_is_production_operation_mode) _document_unavailable_in_production("Component help")
        else _component_manual_service(app, service)
      case GET -> Root / "help" / app / service / operation =>
        if (_is_production_operation_mode) _document_unavailable_in_production("Component help")
        else _component_manual_operation(app, service, operation)
      case req @ GET -> Root / "man" =>
        if (_is_production_operation_mode) _document_unavailable_in_production("System manuals")
        else if (_is_web_authorized("system", "man", "index", Some(req), Some("admin.system.document"))) _system_document()
        else _forbidden_web(req, Some("system"), Some("man"), Some("index"))
      case req @ GET -> Root / "man" / "system" =>
        if (_is_production_operation_mode) _document_unavailable_in_production("System manuals")
        else if (_is_web_authorized("system", "man", "system", Some(req), Some("admin.system.document"))) _system_document()
        else _forbidden_web(req, Some("system"), Some("man"), Some("system"))
      case GET -> Root / "man" / app =>
        if (_is_production_operation_mode) _document_unavailable_in_production("Component manuals")
        else _component_document(app)
      case GET -> Root / "man" / app / documentPath =>
        if (_is_production_operation_mode) _document_unavailable_in_production("Component manuals")
        else _component_document_asset(app, Vector(documentPath))
      case GET -> Root / "man" / app / documentPath / documentName =>
        if (_is_production_operation_mode) _document_unavailable_in_production("Component manuals")
        else _component_document_asset(app, Vector(documentPath, documentName))
      case req @ GET -> Root / "web" / app / "login" =>
        _web_route_alias(req, Vector("web", app, "login")).flatMap {
          case Some(response) => IO.pure(response)
          case None => _login_page(req, app)
        }
      case req @ GET -> Root / "web" / app / "signup" =>
        _web_route_alias(req, Vector("web", app, "signup")).flatMap {
          case Some(response) => IO.pure(response)
          case None => _component_web_app_or_not_found(app, "signup", Some(req))
        }
      case req @ POST -> Root / "web" / app / "login" =>
        _login_submit(req, app)
      case req @ POST -> Root / "web" / app / "logout" =>
        _logout_submit(req, app)
      case req @ GET -> Root / "web" / app / "session" =>
        _current_session(req, app)
      case req @ GET -> Root / "web" / "system" / "jobs" =>
        _job_experience_private(if (_job_experience_web_enabled("system", Vector("jobs")) && _is_web_authorized("system", "jobs", "index", Some(req))) _job_experience_list(req, JobExperienceScope.Mine(None), Some("system")) else _forbidden_web(req, Some("system"), Some("jobs"), Some("index")))
      case req @ GET -> Root / "web" / "system" / "notifications" =>
        _job_experience_private(if (_job_experience_web_enabled("system", Vector("notifications")) && _is_web_authorized("system", "notifications", "index", Some(req))) _job_experience_notifications(req, None, Some("system")) else _forbidden_web(req, Some("system"), Some("notifications"), Some("index")))
      case req @ GET -> Root / "web" / "system" / "jobs" / jobId =>
        _job_experience_private(if (_job_experience_web_enabled("system", Vector("jobs")) && _is_web_authorized("system", "jobs", jobId, Some(req))) _job_experience_detail(req, jobId, JobExperienceScope.Mine(None), Some("system")) else _forbidden_web(req, Some("system"), Some("jobs"), Some(jobId)))
      case req @ POST -> Root / "web" / "system" / "jobs" / jobId / "await" =>
        _job_experience_private(_system_job_await(req, jobId))
      case req @ GET -> Root / "web" / "system" / "admin" =>
        if (_is_web_authorized("system", "admin", "index", Some(req), Some("admin.system.index"))) _system_admin() else _forbidden_web(req, Some("system"), Some("admin"), Some("index"))
      case req @ GET -> Root / "web" / "system" / "admin" / "descriptor" =>
        if (_is_web_authorized("system", "admin", "descriptor", Some(req), Some("admin.system.descriptor"))) _system_admin_descriptor() else _forbidden_web(req, Some("system"), Some("admin"), Some("descriptor"))
      case req @ GET -> Root / "web" / "system" / "admin" / "assembly" / "warnings" =>
        if (_is_web_authorized("system", "admin.assembly", "warnings", Some(req), Some("admin.system.assembly"))) _system_admin_assembly_warnings() else _forbidden_web(req, Some("system"), Some("admin.assembly"), Some("warnings"))
      case req @ GET -> Root / "web" / "system" / "admin" / "assembly" / "report" =>
        if (_is_web_authorized("system", "admin.assembly", "report", Some(req), Some("admin.system.assembly"))) _system_admin_assembly_report() else _forbidden_web(req, Some("system"), Some("admin.assembly"), Some("report"))
      case req @ GET -> Root / "web" / "system" / "admin" / "jobs" =>
        _job_experience_private(if (_job_experience_web_enabled("system", Vector("admin", "jobs")) && _is_web_authorized("system", "admin.jobs", "index", Some(req))) _job_experience_list(req, JobExperienceScope.Operator, Some("system")) else _forbidden_web(req, Some("system"), Some("admin.jobs"), Some("index")))
      case req @ GET -> Root / "web" / "system" / "admin" / "jobs" / jobId =>
        _job_experience_private(if (_job_experience_web_enabled("system", Vector("admin", "jobs")) && _is_web_authorized("system", "admin.jobs", jobId, Some(req))) _job_experience_detail(req, jobId, JobExperienceScope.Operator, Some("system")) else _forbidden_web(req, Some("system"), Some("admin.jobs"), Some(jobId)))
      case req @ GET -> Root / "web" / "system" / "admin" / "knowledge" =>
        if (_is_web_authorized("system", "admin.knowledge", "index", Some(req), Some("admin.system.knowledge"))) _system_admin_knowledge() else _forbidden_web(req, Some("system"), Some("admin.knowledge"), Some("index"))
      case req @ GET -> Root / "web" / "system" / "admin" / "knowledge" / component =>
        if (_is_web_authorized("system", "admin.knowledge", component, Some(req), Some("admin.system.knowledge"))) _system_admin_knowledge_component(component) else _forbidden_web(req, Some("system"), Some("admin.knowledge"), Some(component))
      case req @ GET -> Root / "web" / "system" / "admin" / "knowledge" / component / "nodes" / nodeId =>
        if (_is_web_authorized("system", "admin.knowledge", "node", Some(req), Some("admin.system.knowledge"))) _system_admin_knowledge_node(component, nodeId) else _forbidden_web(req, Some("system"), Some("admin.knowledge"), Some("node"))
      case req @ GET -> Root / "web" / "system" / "admin" / "information" =>
        if (_is_web_authorized("system", "admin.information", "index", Some(req), Some("admin.system.information"))) _system_admin_information() else _forbidden_web(req, Some("system"), Some("admin.information"), Some("index"))
      case req @ GET -> Root / "web" / "system" / "admin" / "information" / component =>
        if (_is_web_authorized("system", "admin.information", component, Some(req), Some("admin.system.information"))) _system_admin_information_component(component) else _forbidden_web(req, Some("system"), Some("admin.information"), Some(component))
      case req @ GET -> Root / "web" / "system" / "admin" / "observability" =>
        if (_is_web_authorized("system", "admin.observability", "index", Some(req), Some("admin.system.observability"))) _system_admin_observability() else _forbidden_web(req, Some("system"), Some("admin.observability"), Some("index"))
      case req @ GET -> Root / "web" / "system" / "admin" / "observability" / "metrics" =>
        if (_is_web_authorized("system", "admin.observability", "metrics", Some(req), Some("admin.system.observability"))) _system_admin_observability_metrics() else _forbidden_web(req, Some("system"), Some("admin.observability"), Some("metrics"))
      case req @ GET -> Root / "web" / "system" / "admin" / "observability" / "diagnostics" =>
        if (_is_web_authorized("system", "admin.observability", "diagnostics", Some(req), Some("admin.system.observability"))) _system_admin_observability_diagnostics() else _forbidden_web(req, Some("system"), Some("admin.observability"), Some("diagnostics"))
      case req @ GET -> Root / "web" / "system" / "admin" / "observability" / "diagnostics" / scope / diagnosticKey =>
        if (_is_web_authorized("system", "admin.observability", "diagnostics", Some(req), Some("admin.system.observability"))) _system_admin_observability_diagnostic(scope, diagnosticKey) else _forbidden_web(req, Some("system"), Some("admin.observability"), Some("diagnostics"))
      case req @ GET -> Root / "web" / "system" / "admin" / "observability" / "payloads" / id =>
        if (_is_web_authorized("system", "admin.observability", "payloads", Some(req), Some("admin.system.observability"))) _system_admin_observability_payload(id) else _forbidden_web(req, Some("system"), Some("admin.observability"), Some("payloads"))
      case req @ GET -> Root / "web" / "blob" / "admin" =>
        if (_is_web_authorized("blob", "admin", "index", Some(req))) _blob_admin() else _forbidden_web(req, Some("blob"), Some("admin"), Some("index"))
      case req @ GET -> Root / "web" / "blob" / "admin" / "blobs" =>
        if (_is_web_authorized("blob", "admin.blobs", "index", Some(req))) _blob_admin_blobs(req) else _forbidden_web(req, Some("blob"), Some("admin.blobs"), Some("index"))
      case req @ GET -> Root / "web" / "blob" / "admin" / "blobs" / id =>
        if (_is_web_authorized("blob", "admin.blobs", id, Some(req))) _blob_admin_blob(req, id) else _forbidden_web(req, Some("blob"), Some("admin.blobs"), Some(id))
      case req @ GET -> Root / "web" / "blob" / "admin" / "blobs" / id / "delete" =>
        if (_is_web_authorized("blob", "admin.blobs", "delete", Some(req), Some("admin.entity.update"))) _blob_admin_blob_delete(req, id) else _forbidden_web(req, Some("blob"), Some("admin.blobs"), Some("delete"))
      case req @ POST -> Root / "web" / "blob" / "admin" / "blobs" / id / "delete" =>
        if (_is_web_authorized("blob", "admin.blobs", "delete", Some(req), Some("admin.entity.update"))) _blob_admin_blob_delete_submit(req, id) else _forbidden_web(req, Some("blob"), Some("admin.blobs"), Some("delete"))
      case req @ GET -> Root / "web" / "blob" / "admin" / "associations" =>
        if (_is_web_authorized("blob", "admin.associations", "index", Some(req))) _blob_admin_associations(req) else _forbidden_web(req, Some("blob"), Some("admin.associations"), Some("index"))
      case req @ POST -> Root / "web" / "blob" / "admin" / "associations" / "attach" =>
        if (_is_web_authorized("blob", "admin.associations", "attach", Some(req), Some("admin.entity.update"))) _blob_admin_association_attach(req) else _forbidden_web(req, Some("blob"), Some("admin.associations"), Some("attach"))
      case req @ POST -> Root / "web" / "blob" / "admin" / "associations" / "detach" =>
        if (_is_web_authorized("blob", "admin.associations", "detach", Some(req), Some("admin.entity.update"))) _blob_admin_association_detach(req) else _forbidden_web(req, Some("blob"), Some("admin.associations"), Some("detach"))
      case req @ GET -> Root / "web" / "blob" / "admin" / "store" =>
        if (_is_web_authorized("blob", "admin.store", "index", Some(req))) _blob_admin_store(req) else _forbidden_web(req, Some("blob"), Some("admin.store"), Some("index"))
      case req @ GET -> Root / "web" / "admin" =>
        if (_is_web_authorized("admin", "application", "index", Some(req), Some("admin.application.index"))) _application_admin() else _forbidden_web(req, Some("admin"), Some("application"), Some("index"))
      case req @ GET -> Root / "web" / "admin" / "associations" =>
        if (_is_web_authorized("admin", "associations", "index", Some(req), Some("admin.entity.read"))) _admin_associations(req) else _forbidden_web(req, Some("admin"), Some("associations"), Some("index"))
      case req @ POST -> Root / "web" / "admin" / "associations" / "attach" =>
        if (_is_web_authorized("admin", "associations", "attach", Some(req), Some("admin.entity.update"))) _admin_association_attach(req) else _forbidden_web(req, Some("admin"), Some("associations"), Some("attach"))
      case req @ POST -> Root / "web" / "admin" / "associations" / "detach" =>
        if (_is_web_authorized("admin", "associations", "detach", Some(req), Some("admin.entity.update"))) _admin_association_detach(req) else _forbidden_web(req, Some("admin"), Some("associations"), Some("detach"))
      case req @ GET -> Root / "web" / "admin" / "tags" =>
        if (_is_web_authorized("admin", "tags", "index", Some(req), Some("admin.entity.read"))) _admin_tags(req) else _forbidden_web(req, Some("admin"), Some("tags"), Some("index"))
      case req @ POST -> Root / "web" / "admin" / "tags" / "create" =>
        if (_is_web_authorized("admin", "tags", "create", Some(req), Some("admin.entity.update"))) _admin_tag_create(req) else _forbidden_web(req, Some("admin"), Some("tags"), Some("create"))
      case req @ POST -> Root / "web" / "admin" / "tags" / "update" =>
        if (_is_web_authorized("admin", "tags", "update", Some(req), Some("admin.entity.update"))) _admin_tag_update(req) else _forbidden_web(req, Some("admin"), Some("tags"), Some("update"))
      case req @ POST -> Root / "web" / "admin" / "tags" / "move" =>
        if (_is_web_authorized("admin", "tags", "move", Some(req), Some("admin.entity.update"))) _admin_tag_move(req) else _forbidden_web(req, Some("admin"), Some("tags"), Some("move"))
      case req @ POST -> Root / "web" / "admin" / "tags" / "attach" =>
        if (_is_web_authorized("admin", "tags", "attach", Some(req), Some("admin.entity.update"))) _admin_tag_attach(req) else _forbidden_web(req, Some("admin"), Some("tags"), Some("attach"))
      case req @ POST -> Root / "web" / "admin" / "tags" / "detach" =>
        if (_is_web_authorized("admin", "tags", "detach", Some(req), Some("admin.entity.update"))) _admin_tag_detach(req) else _forbidden_web(req, Some("admin"), Some("tags"), Some("detach"))
      case req @ GET -> Root / "web" / "tag" / "tags" =>
        if (_is_web_authorized("tag", "tags", "index", Some(req))) _app_tags(req) else _forbidden_web(req, Some("tag"), Some("tags"), Some("index"))
      case req @ POST -> Root / "web" / "tag" / "tags" / "create" =>
        if (_is_web_authorized("tag", "tags", "create", Some(req))) _app_tag_create(req) else _forbidden_web(req, Some("tag"), Some("tags"), Some("create"))
      case req @ POST -> Root / "web" / "tag" / "tags" / "update" =>
        if (_is_web_authorized("tag", "tags", "update", Some(req))) _app_tag_update(req) else _forbidden_web(req, Some("tag"), Some("tags"), Some("update"))
      case req @ POST -> Root / "web" / "tag" / "tags" / "move" =>
        if (_is_web_authorized("tag", "tags", "move", Some(req))) _app_tag_move(req) else _forbidden_web(req, Some("tag"), Some("tags"), Some("move"))
      case req @ GET -> Root / "web" / app / "tags" =>
        if (_is_web_authorized(app, "tags", "index", Some(req))) _app_tags_in_shell(req, app) else _forbidden_web(req, Some(app), Some("tags"), Some("index"))
      case req @ POST -> Root / "web" / app / "tags" / "create" =>
        if (_is_web_authorized(app, "tags", "create", Some(req))) _app_tag_create_in_shell(req, app) else _forbidden_web(req, Some(app), Some("tags"), Some("create"))
      case req @ POST -> Root / "web" / app / "tags" / "update" =>
        if (_is_web_authorized(app, "tags", "update", Some(req))) _app_tag_update_in_shell(req, app) else _forbidden_web(req, Some(app), Some("tags"), Some("update"))
      case req @ POST -> Root / "web" / app / "tags" / "move" =>
        if (_is_web_authorized(app, "tags", "move", Some(req))) _app_tag_move_in_shell(req, app) else _forbidden_web(req, Some(app), Some("tags"), Some("move"))
      case req @ GET -> Root / "web" / app / "notifications" =>
        _job_experience_private(if (_job_experience_web_enabled(app, Vector("notifications")) && _is_web_authorized(app, "notifications", "index", Some(req))) _job_experience_notifications(req, Some(NamingConventions.toNormalizedSegment(app)), Some(app)) else _forbidden_web(req, Some(app), Some("notifications"), Some("index")))
      case GET -> Root / "web" / app / "dashboard" / "state" =>
        _dashboard_state(Some(app))
      case req @ GET -> Root / "web" / app / "jobs" =>
        _job_experience_private(if (_job_experience_web_enabled(app, Vector("jobs")) && _is_web_authorized(app, "jobs", "index", Some(req))) _job_experience_list(req, JobExperienceScope.Mine(Some(NamingConventions.toNormalizedSegment(app))), Some(app)) else _forbidden_web(req, Some(app), Some("jobs"), Some("index")))
      case req @ GET -> Root / "web" / app / "jobs" / jobId =>
        _job_experience_private(if (_job_experience_web_enabled(app, Vector("jobs")) && _is_web_authorized(app, "jobs", jobId, Some(req))) _job_experience_detail(req, jobId, JobExperienceScope.Mine(Some(NamingConventions.toNormalizedSegment(app))), Some(app)) else _forbidden_web(req, Some(app), Some("jobs"), Some(jobId)))
      case req @ GET -> Root / "web" / app / "admin" / "jobs" =>
        _job_experience_private(if (_job_experience_web_enabled(app, Vector("admin", "jobs")) && _is_web_authorized(app, "admin.jobs", "index", Some(req))) _job_experience_list(req, JobExperienceScope.Application(NamingConventions.toNormalizedSegment(app)), Some(app)) else _forbidden_web(req, Some(app), Some("admin.jobs"), Some("index")))
      case req @ GET -> Root / "web" / app / "admin" / "jobs" / jobId =>
        _job_experience_private(if (_job_experience_web_enabled(app, Vector("admin", "jobs")) && _is_web_authorized(app, "admin.jobs", jobId, Some(req))) _job_experience_detail(req, jobId, JobExperienceScope.Application(NamingConventions.toNormalizedSegment(app)), Some(app)) else _forbidden_web(req, Some(app), Some("admin.jobs"), Some(jobId)))
      case req @ GET -> Root / "web" / app / "admin" =>
        if (_is_web_authorized(app, "admin", "index", Some(req))) _component_admin(app) else _forbidden_web(req, Some(app), Some("admin"), Some("index"))
      case req @ GET -> Root / "web" / app / "admin" / "descriptor" =>
        if (_is_web_authorized(app, "admin", "descriptor", Some(req))) _component_admin_descriptor(app) else _forbidden_web(req, Some(app), Some("admin"), Some("descriptor"))
      case req @ GET -> Root / "web" / app / "admin" / "entities" =>
        if (_is_web_authorized(app, "admin.entities", "index", Some(req))) _component_admin_entities(app) else _forbidden_web(req, Some(app), Some("admin.entities"), Some("index"))
      case req @ GET -> Root / "web" / app / "admin" / "entities" / entity =>
        if (_is_web_authorized(app, "admin.entities", entity, Some(req))) _component_admin_entity_type(req, app, entity) else _forbidden_web(req, Some(app), Some("admin.entities"), Some(entity))
      case req @ GET -> Root / "web" / app / "admin" / "entities" / entity / "new" =>
        if (_is_web_authorized(app, "admin.entities", entity, Some(req))) _component_admin_entity_new(app, entity) else _forbidden_web(req, Some(app), Some("admin.entities"), Some(entity))
      case req @ GET -> Root / "web" / app / "admin" / "entities" / entity / id / "edit" =>
        if (_is_web_authorized(app, "admin.entities", entity, Some(req))) _component_admin_entity_edit(req, app, entity, id) else _forbidden_web(req, Some(app), Some("admin.entities"), Some(entity))
      case req @ GET -> Root / "web" / app / "admin" / "entities" / entity / id =>
        if (_is_web_authorized(app, "admin.entities", entity, Some(req))) _component_admin_entity_detail(req, app, entity, id) else _forbidden_web(req, Some(app), Some("admin.entities"), Some(entity))
      case req @ GET -> Root / "web" / app / "admin" / "data" =>
        if (_is_web_authorized(app, "admin.data", "index", Some(req))) _component_admin_data(app) else _forbidden_web(req, Some(app), Some("admin.data"), Some("index"))
      case req @ GET -> Root / "web" / app / "admin" / "data" / data =>
        if (_is_web_authorized(app, "admin.data", data, Some(req))) _component_admin_data_type(req, app, data) else _forbidden_web(req, Some(app), Some("admin.data"), Some(data))
      case req @ GET -> Root / "web" / app / "admin" / "data" / data / "new" =>
        if (_is_web_authorized(app, "admin.data", data, Some(req))) _component_admin_data_new(app, data) else _forbidden_web(req, Some(app), Some("admin.data"), Some(data))
      case req @ GET -> Root / "web" / app / "admin" / "data" / data / id / "edit" =>
        if (_is_web_authorized(app, "admin.data", data, Some(req))) _component_admin_data_edit(app, data, id) else _forbidden_web(req, Some(app), Some("admin.data"), Some(data))
      case req @ GET -> Root / "web" / app / "admin" / "data" / data / id =>
        if (_is_web_authorized(app, "admin.data", data, Some(req))) _component_admin_data_detail(app, data, id) else _forbidden_web(req, Some(app), Some("admin.data"), Some(data))
      case req @ GET -> Root / "web" / app / "admin" / "aggregates" =>
        if (_is_web_authorized(app, "admin.aggregates", "index", Some(req))) _component_admin_aggregates(app) else _forbidden_web(req, Some(app), Some("admin.aggregates"), Some("index"))
      case req @ GET -> Root / "web" / app / "admin" / "aggregates" / aggregate / id =>
        if (_is_web_authorized(app, "admin.aggregates", aggregate, Some(req))) _component_admin_aggregate_instance_detail(app, aggregate, id) else _forbidden_web(req, Some(app), Some("admin.aggregates"), Some(aggregate))
      case req @ GET -> Root / "web" / app / "admin" / "aggregates" / aggregate =>
        if (_is_web_authorized(app, "admin.aggregates", aggregate, Some(req))) _component_admin_aggregate_detail(req, app, aggregate) else _forbidden_web(req, Some(app), Some("admin.aggregates"), Some(aggregate))
      case req @ GET -> Root / "web" / app / "admin" / "views" =>
        if (_is_web_authorized(app, "admin.views", "index", Some(req))) _component_admin_views(app) else _forbidden_web(req, Some(app), Some("admin.views"), Some("index"))
      case req @ GET -> Root / "web" / app / "admin" / "views" / view / id =>
        if (_is_web_authorized(app, "admin.views", view, Some(req))) _component_admin_view_instance_detail(app, view, id) else _forbidden_web(req, Some(app), Some("admin.views"), Some(view))
      case req @ GET -> Root / "web" / app / "admin" / "views" / view =>
        if (_is_web_authorized(app, "admin.views", view, Some(req))) _component_admin_view_detail(req, app, view) else _forbidden_web(req, Some(app), Some("admin.views"), Some(view))
      case req @ GET -> Root / "web" / app / "admin" / page =>
        engine.webDescriptor.adminPage(app, page) match {
          case Some(entry) =>
            if (_is_web_authorized(app, "admin.pages", entry.normalizedName, Some(req), Some(entry.effectivePermission)))
              _component_admin_page(app, entry)
            else
              _forbidden_web(req, Some(app), Some("admin.pages"), Some(entry.normalizedName))
          case None =>
            IO.pure(HResponse[IO](HStatus.NotFound).withEntity("Component admin page not found"))
        }
      case GET -> Root / "web" / app / "document" =>
        if (_is_production_operation_mode) _document_unavailable_in_production("Component documents")
        else _component_document(app)
      case GET -> Root / "web" / app / "document" / "specification" =>
        if (_is_production_operation_mode) _document_unavailable_in_production("Component help")
        else _component_manual(app)
      case GET -> Root / "web" / app / "document" / "specification" / service =>
        if (_is_production_operation_mode) _document_unavailable_in_production("Component help")
        else _component_manual_service(app, service)
      case GET -> Root / "web" / app / "document" / "specification" / service / operation =>
        if (_is_production_operation_mode) _document_unavailable_in_production("Component help")
        else _component_manual_operation(app, service, operation)
      case GET -> Root / "web" / app / "document" / documentPath =>
        if (_is_production_operation_mode) _document_unavailable_in_production("Component documents")
        else _component_document_asset(app, Vector(documentPath))
      case GET -> Root / "web" / app / "document" / documentPath / documentName =>
        if (_is_production_operation_mode) _document_unavailable_in_production("Component documents")
        else _component_document_asset(app, Vector(documentPath, documentName))
      case req @ GET -> Root / "web" =>
        _web_route_alias(req, Vector("web")).flatMap {
          case Some(response) => IO.pure(response)
          case None => _web_application_entry(req)
        }
      case GET -> Root / "web" / "" =>
        IO.pure(_temporary_redirect("/web"))
      case req @ GET -> Root / "web" / app / "" =>
        _web_route_alias(req, Vector("web", app)).flatMap {
          case Some(response) => IO.pure(response)
          case None =>
            _component_web_entry_app(app) match {
              case Right(Some(entryapp)) =>
                _component_web_app(app, entryapp.normalizedName, Vector.empty, Some(req))
              case Left(message) =>
                _web_error_response(Some(app), HStatus.InternalServerError, message, req.uri.path.renderString)
              case Right(None) =>
                IO.pure(_temporary_redirect(_redirect_target_with_query(req, s"/web/$app")))
            }
        }
      case req @ GET -> _ if _web_component_route_asset_path(req).nonEmpty =>
        val (component, webApp, assetPath) = _web_component_route_asset_path(req).get
        _web_app_asset(component, webApp, assetPath)
      case req @ GET -> _ if _web_component_asset_path(req).nonEmpty =>
        val (component, webApp, assetPath) = _web_component_asset_path(req).get
        _web_app_asset(component, webApp, assetPath)
      case req @ GET -> _ if _web_alias_asset_path(req).nonEmpty =>
        val (app, assetPath) = _web_alias_asset_path(req).get
        _web_route_alias_asset(app, assetPath)
      case req @ GET -> _ if _web_component_app_route_path(req).nonEmpty =>
        val (component, webApp, page) = _web_component_app_route_path(req).get
        _component_web_app(component, webApp, page, Some(req))
      case req @ GET -> Root / "web" / app =>
        _web_route_alias(req, Vector("web", app)).flatMap {
          case Some(response) => IO.pure(response)
          case None => _component_web_entry_or_not_found(app, Some(req))
        }
      case req @ GET -> Root / "web" / first / second =>
        _web_route_alias(req, Vector("web", first, second)).flatMap {
          case Some(response) => IO.pure(response)
          case None => _component_web_app_or_not_found(first, second, Some(req))
        }
      case GET -> Root / "form" / app =>
        _form_index(app)
      case req @ GET -> Root / "form" / app / service / operation =>
        _operation_form(req, app, service, operation)
      case req @ GET -> Root / "form-api" / app / "admin" / "entities" / entity =>
        _component_admin_entity_form_api_definition(req, app, entity)
      case req @ GET -> Root / "form-api" / app / "admin" / "entities" / entity / id / "update" =>
        _component_admin_entity_update_form_api_definition(req, app, entity, id)
      case req @ GET -> Root / "form-api" / app / "admin" / "data" / data =>
        _component_admin_data_form_api_definition(req, app, data)
      case req @ GET -> Root / "form-api" / app / "admin" / "data" / data / id / "update" =>
        _component_admin_data_update_form_api_definition(req, app, data, id)
      case req @ GET -> Root / "form-api" / app / "admin" / "views" / view =>
        _component_admin_view_form_api_definition(req, app, view)
      case req @ GET -> Root / "form-api" / app / "admin" / "aggregates" / aggregate =>
        _component_admin_aggregate_form_api_definition(req, app, aggregate)
      case req @ GET -> Root / "form-api" / app / service / operation =>
        _operation_form_api_definition(req, app, service, operation)
      case req @ GET -> Root / "form" / app / service / operation / "result" =>
        _operation_form_result(req, app, service, operation)
      case req @ GET -> Root / "form" / app / service / operation / "continue" / id =>
        _operation_form_continue(req, app, service, operation, id)
      case req @ POST -> Root / "form" / app / service / operation / "jobs" / jobId / "await" =>
        _await_operation_form_job(req, app, service, operation, jobId)
      case req @ POST -> Root / "form" / app / "admin" / "entities" / entity / "create" =>
        _submit_component_admin_entity_create(req, app, entity)
      case req @ POST -> Root / "form" / app / "admin" / "entities" / entity / id / "update" =>
        _submit_component_admin_entity_update(req, app, entity, id)
      case req @ POST -> Root / "form" / app / "admin" / "data" / data / "create" =>
        _submit_component_admin_data_create(req, app, data)
      case req @ POST -> Root / "form" / app / "admin" / "data" / data / id / "update" =>
        _submit_component_admin_data_update(req, app, data, id)
      case req @ POST -> Root / "form" / app / service / operation =>
        _submit_operation_form(req, app, service, operation)
      case req @ POST -> Root / "form-api" / app / service / operation / "validate" =>
        _validate_operation_form_api(req, app, service, operation)
      case req @ POST -> Root / "form-api" / app / service / operation =>
        _submit_operation_form_api(req, app, service, operation)
      case req if _is_rest_compatibility_request(req) =>
        IO.pure(_temporary_redirect(_rest_latest_stable_target(req)))
      case req if _is_rest_v1_request(req) =>
        try {
          val started = System.nanoTime()
          for {
            raw <- _to_http_request(req, Some(_rest_execution_path(req)))
            res <- raw.flatMap(core =>
              _rest_mutation_request_with_original_method(req, core, originalmethod.getOrElse(req.method))) match {
              case Consequence.Success(core) =>
                _to_http_execution_response(
                  engine.executeWithExecutionResponse(_canonicalize_presentation_component_request(core)),
                  Some(req),
                  None,
                  None,
                  None
                )
              case Consequence.Failure(conclusion) =>
                _web_error_response(
                  None,
                  conclusion,
                  req.uri.path.renderString,
                  req.method.name
                )
            }
          } yield {
            val response =
              if (_is_job_experience_rest_request(req))
                res.putHeaders(Header.Raw(CIString("Cache-Control"), "private, no-store"))
              else
                res
            RuntimeDashboardMetrics.recordHtmlRequest(
              req.method.name,
              req.uri.path.renderString,
              response.status.code,
              (System.nanoTime() - started) / 1000000L
            )
            response
          }
        } catch {
          case e: Throwable =>
            e.printStackTrace(Console.err)
            RuntimeDashboardMetrics.recordHtmlRequest(
              req.method.name,
              req.uri.path.renderString,
              HStatus.InternalServerError.code,
              0L
            )
            val response = HResponse[IO](HStatus.InternalServerError)
            IO.pure(
              if (_is_job_experience_rest_request(req))
                response.putHeaders(Header.Raw(CIString("Cache-Control"), "private, no-store"))
              else response
            )
        }
      case _ =>
        IO.pure(HResponse[IO](HStatus.NotFound).withEntity("Route not found"))
  }

  private def _mcp_websocket(
    wsb: WebSocketBuilder2[IO],
    adapter: McpJsonRpcAdapter
  ): IO[HResponse[IO]] =
    Queue.unbounded[IO, WebSocketFrame].flatMap { queue =>
      val send = Stream.repeatEval(queue.take)
      val receive: Pipe[IO, WebSocketFrame, Unit] = _.evalMap {
        case WebSocketFrame.Text(text, _) =>
          adapter.handleWebSocketCompatibility(text).responseBody match {
            case Some(body) => queue.offer(WebSocketFrame.Text(body.noSpaces))
            case None => IO.unit
          }
        case _ =>
          IO.unit
      }
      wsb.build(send, receive)
    }

  private def _mcp_json_rpc(
    req: HRequest[IO],
    adapter: McpJsonRpcAdapter
  ): IO[HResponse[IO]] =
    req.as[String].map { body =>
      val protocolversion = _single_header_value(req, "MCP-Protocol-Version")
      adapter.handle(body, protocolversion) match {
        case McpJsonRpcOutcome.Response(json) =>
          _mcp_json_response(json)
        case McpJsonRpcOutcome.AcceptedNotification =>
          HResponse[IO](HStatus.Accepted)
        case McpJsonRpcOutcome.ProtocolFailure(Some(json)) =>
          _mcp_json_response(json)
        case McpJsonRpcOutcome.ProtocolFailure(None) =>
          HResponse[IO](HStatus.BadRequest)
      }
    }

  private def _mcp_json_response(body: Json): HResponse[IO] =
    HResponse[IO](HStatus.Ok)
      .withEntity(body.noSpaces)
      .withContentType(`Content-Type`(MediaType.application.json, Some(Charset.`UTF-8`)))

  private def _single_header_value(
    req: HRequest[IO],
    name: String
  ): Option[String] = {
    val values = req.headers.headers.collect {
      case header if header.name == CIString(name) => header.value
    }
    values match {
      case List(value) => Some(value)
      case _ => None
    }
  }

  private def _bootstrap_css(): IO[HResponse[IO]] =
    IO.pure(
      HResponse[IO](HStatus.Ok)
        .withEntity(StaticFormAppAssets.bootstrapCss)
        .withContentType(`Content-Type`(MediaType.text.css, Some(Charset.`UTF-8`)))
    )

  private def _bootstrap_bundle_js(): IO[HResponse[IO]] =
    IO.pure(
      HResponse[IO](HStatus.Ok)
        .withEntity(StaticFormAppAssets.bootstrapBundleJs)
        .withContentType(`Content-Type`(MediaType.application.javascript, Some(Charset.`UTF-8`)))
    )

  private def _textus_widgets_css(): IO[HResponse[IO]] =
    IO.pure(
      HResponse[IO](HStatus.Ok)
        .withEntity(StaticFormAppAssets.textusWidgetsCss)
        .withContentType(`Content-Type`(MediaType.text.css, Some(Charset.`UTF-8`)))
    )

  private def _textus_widgets_js(): IO[HResponse[IO]] =
    IO.pure(
      HResponse[IO](HStatus.Ok)
        .withEntity(StaticFormAppAssets.textusWidgetsJs)
        .withContentType(`Content-Type`(MediaType.application.javascript, Some(Charset.`UTF-8`)))
    )

  private def _textus_bootstrap_material_css(): IO[HResponse[IO]] =
    IO.pure(
      HResponse[IO](HStatus.Ok)
        .withEntity(StaticFormAppAssets.textusBootstrapMaterialCss)
        .withContentType(`Content-Type`(MediaType.text.css, Some(Charset.`UTF-8`)))
    )

  private def _textus_material_icons_css(): IO[HResponse[IO]] =
    IO.pure(
      HResponse[IO](HStatus.Ok)
        .withEntity(StaticFormAppAssets.textusMaterialIconsCss)
        .withContentType(`Content-Type`(MediaType.text.css, Some(Charset.`UTF-8`)))
    )

  private def _textus_material_icons_svg(): IO[HResponse[IO]] =
    IO.pure(
      HResponse[IO](HStatus.Ok)
        .withEntity(StaticFormAppAssets.textusMaterialIconsSvg)
        .withContentType(`Content-Type`(_media_type("image/svg+xml"), Some(Charset.`UTF-8`)))
    )

  private def _textus_calltree_js(): IO[HResponse[IO]] =
    IO.pure(
      HResponse[IO](HStatus.Ok)
        .withEntity(StaticFormAppAssets.textusCalltreeJs)
        .withContentType(`Content-Type`(MediaType.application.javascript, Some(Charset.`UTF-8`)))
    )

  private def _textus_form_debug_js(): IO[HResponse[IO]] =
    IO.pure(
      HResponse[IO](HStatus.Ok)
        .withEntity(StaticFormAppAssets.textusFormDebugJs)
        .withContentType(`Content-Type`(MediaType.application.javascript, Some(Charset.`UTF-8`)))
    )

  private def _subsystem_dashboard(): IO[HResponse[IO]] = {
    val p = _static_form_app_renderer.renderSubsystemDashboard(engine.runtimeSubsystem)
    _html(p)
  }

  private def _dashboard_state(
    componentname: Option[String]
  ): IO[HResponse[IO]] =
    _static_form_app_renderer.renderDashboardState(engine.runtimeSubsystem, componentname) match {
      case Some(p) =>
        IO.pure(
          HResponse[IO](HStatus.Ok)
            .withEntity(p.body)
            .withContentType(`Content-Type`(MediaType.application.json, Some(Charset.`UTF-8`)))
        )
      case None =>
        IO.pure(HResponse[IO](HStatus.NotFound).withEntity("""{"error":{"code":"NOT_FOUND","message":"Dashboard target not found"}}"""))
    }

  private def _system_performance(): IO[HResponse[IO]] = {
    val p = _static_form_app_renderer.renderSystemPerformance(engine.runtimeSubsystem)
    _html(p)
  }

  private def _system_admin(): IO[HResponse[IO]] = {
    val p = _static_form_app_renderer.renderSystemAdmin(engine.runtimeSubsystem, engine.webDescriptor)
    _html(p)
  }

  private def _system_admin_descriptor(): IO[HResponse[IO]] = {
    val p = _static_form_app_renderer.renderSystemAdminDescriptor(engine.webDescriptor)
    _html(p)
  }

  private def _system_admin_assembly_warnings(): IO[HResponse[IO]] =
    _html(_static_form_app_renderer.renderSystemAdminAssemblyWarnings(engine.runtimeSubsystem))

  private def _system_admin_assembly_report(): IO[HResponse[IO]] =
    _html(_static_form_app_renderer.renderSystemAdminAssemblyReport(engine.runtimeSubsystem))

  private def _system_admin_jobs(): IO[HResponse[IO]] =
    _html(_static_form_app_renderer.renderSystemAdminJobs(engine.runtimeSubsystem))

  private def _system_admin_job(
    req: org.http4s.Request[IO],
    jobid: String
  ): IO[HResponse[IO]] =
    JobId.parse(jobid).toOption.flatMap(engine.runtimeSubsystem.jobEngine.query) match {
      case Some(model) =>
        _html(_static_form_app_renderer.renderSystemAdminJob(engine.runtimeSubsystem, model))
      case None =>
        _html_status(_static_form_app_renderer.renderSystemJobResult(jobid, HttpResponse.notFound(s"job not found: $jobid")), HStatus.NotFound)
    }

  private def _system_admin_knowledge(): IO[HResponse[IO]] =
    _html(_static_form_app_renderer.renderSystemAdminKnowledge(engine.runtimeSubsystem))

  private def _system_admin_knowledge_component(
    component: String
  ): IO[HResponse[IO]] =
    _static_form_app_renderer.renderSystemAdminKnowledgeComponent(engine.runtimeSubsystem, component) match {
      case Some(page) =>
        _html(page)
      case None =>
        _web_error_response(
          Some("system"),
          HStatus.NotFound,
          s"knowledge component not found: $component",
          s"/web/system/admin/knowledge/$component"
        )
    }

  private def _system_admin_knowledge_node(
    component: String,
    nodeid: String
  ): IO[HResponse[IO]] =
    _static_form_app_renderer.renderSystemAdminKnowledgeNode(engine.runtimeSubsystem, component, nodeid) match {
      case Some(page) =>
        _html(page)
      case None =>
        _web_error_response(
          Some("system"),
          HStatus.NotFound,
          s"knowledge node not found: $component/$nodeid",
          s"/web/system/admin/knowledge/$component/nodes/$nodeid"
        )
    }

  private def _system_admin_information(): IO[HResponse[IO]] =
    _html(_static_form_app_renderer.renderSystemAdminInformation(engine.runtimeSubsystem))

  private def _system_admin_information_component(
    component: String
  ): IO[HResponse[IO]] =
    _static_form_app_renderer.renderSystemAdminInformationComponent(engine.runtimeSubsystem, component) match {
      case Some(page) =>
        _html(page)
      case None =>
        _web_error_response(
          Some("system"),
          HStatus.NotFound,
          s"information component not found: $component",
          s"/web/system/admin/information/$component"
        )
    }

  private def _system_admin_observability(): IO[HResponse[IO]] =
    _html(_static_form_app_renderer.renderSystemAdminObservability(engine.runtimeSubsystem))

  private def _system_admin_observability_metrics(): IO[HResponse[IO]] =
    _html(_static_form_app_renderer.renderSystemAdminObservabilityMetrics(engine.runtimeSubsystem))

  private def _system_admin_observability_diagnostics(): IO[HResponse[IO]] =
    _html(_static_form_app_renderer.renderSystemAdminObservabilityDiagnostics())

  private def _system_admin_observability_diagnostic(
    scope: String,
    diagnostickey: String
  ): IO[HResponse[IO]] =
    _static_form_app_renderer.renderSystemAdminObservabilityDiagnostic(scope, diagnostickey) match {
      case Some(page) =>
        _html(page)
      case None =>
        _web_error_response(
          Some("system"),
          HStatus.NotFound,
          s"diagnostic not found: $scope/$diagnostickey",
          s"/web/system/admin/observability/diagnostics/$scope/$diagnostickey"
        )
    }

  private def _system_admin_observability_payload(
    id: String
  ): IO[HResponse[IO]] = {
    val safe = id.matches("[A-Za-z0-9._-]+")
    val runtimeconfig = RuntimeConfig.from(engine.runtimeSubsystem.configuration)
    val config = runtimeconfig.diagnosticPayloadExternalizationConfig
    if (!safe)
      _web_error_response(Some("system"), HStatus.BadRequest, "invalid diagnostic payload id", s"/web/system/admin/observability/payloads/$id")
    else if (id.startsWith("blob-"))
      DiagnosticPayloadReferenceCodec.decodeBlobRef(id) match {
        case Some(ref) =>
          _system_admin_observability_blob_payload(id, ref, runtimeconfig)
        case None =>
          _web_error_response(Some("system"), HStatus.BadRequest, "invalid diagnostic blob payload id", s"/web/system/admin/observability/payloads/$id")
      }
    else
      _find_observability_payload(config.localRoot, id) match {
        case Some(path) =>
          IO.pure(
            HResponse[IO](HStatus.Ok)
              .withBodyStream(fs2.io.readInputStream(IO(Files.newInputStream(path)), 8192, closeAfterUse = true))
              .withContentType(`Content-Type`(MediaType.application.json))
          )
        case None =>
          _web_error_response(Some("system"), HStatus.NotFound, s"diagnostic payload not found: $id", s"/web/system/admin/observability/payloads/$id")
      }
  }

  private def _system_admin_observability_blob_payload(
    id: String,
    ref: BlobStorageRef,
    runtimeconfig: RuntimeConfig
  ): IO[HResponse[IO]] =
    BlobStoreFactory.create(runtimeconfig.blobStoreConfig).flatMap(_.get(ref)) match {
      case Consequence.Success(result) =>
        val mime = MediaType.parse(result.contentType.header).fold(_ => MediaType.application.`octet-stream`, identity)
        IO.pure(
          HResponse[IO](HStatus.Ok)
            .withBodyStream(fs2.io.readInputStream(IO(result.payload.openInputStream()), 8192, closeAfterUse = true))
            .withContentType(`Content-Type`(mime))
        )
      case Consequence.Failure(conclusion) =>
        _web_error_response(Some("system"), HStatus.NotFound, s"diagnostic blob payload not found: $id: ${conclusion.display}", s"/web/system/admin/observability/payloads/$id")
    }

  private def _find_observability_payload(
    root: Path,
    id: String
  ): Option[Path] = {
    val base = root.toAbsolutePath.normalize
    if (!Files.exists(base))
      None
    else {
      val direct = base.resolve(id).normalize
      if (direct.startsWith(base) && Files.isRegularFile(direct))
        Some(direct)
      else {
        val dirs = Files.newDirectoryStream(base)
        try {
          dirs.iterator().asScala
            .map(_.resolve(id).normalize)
            .find(path => path.startsWith(base) && Files.isRegularFile(path))
        } finally {
          dirs.close()
        }
      }
    }
  }

  private def _application_admin(): IO[HResponse[IO]] =
    _html(_static_form_app_renderer.renderApplicationAdmin(engine.runtimeSubsystem, engine.webDescriptor))

  private def _blob_admin(): IO[HResponse[IO]] =
    _html(_static_form_app_renderer.renderBlobAdmin(), Some("blob"))

  private def _blob_admin_blobs(req: HRequest[IO]): IO[HResponse[IO]] =
    _blob_admin_page(
      req,
      _static_form_app_renderer.renderBlobAdminBlobs(engine.runtimeSubsystem, _query_values(req), _blob_admin_request_properties(req)),
      Some("admin.blobs"),
      Some("index")
    )

  private def _blob_admin_blob(req: HRequest[IO], id: String): IO[HResponse[IO]] =
    _blob_admin_page(
      req,
      _static_form_app_renderer.renderBlobAdminBlobDetail(engine.runtimeSubsystem, id, _blob_admin_request_properties(req)),
      Some("admin.blobs"),
      Some(id)
    )

  private def _blob_admin_blob_delete(req: HRequest[IO], id: String): IO[HResponse[IO]] =
    _blob_admin_page(
      req,
      _static_form_app_renderer.renderBlobAdminBlobDelete(engine.runtimeSubsystem, id, _blob_admin_request_properties(req)),
      Some("admin.blobs"),
      Some("delete")
    )

  private def _blob_admin_blob_delete_submit(req: HRequest[IO], id: String): IO[HResponse[IO]] =
    for {
      form <- _to_form_record(req)
      response <- _blob_admin_page(
        req,
        _static_form_app_renderer.renderBlobAdminBlobDeleteResult(engine.runtimeSubsystem, id, form.asMap.map { case (k, v) => k -> v.toString }, _blob_admin_request_properties(req)),
        Some("admin.blobs"),
        Some("delete")
      )
    } yield response

  private def _blob_admin_associations(req: HRequest[IO]): IO[HResponse[IO]] =
    _blob_admin_page(
      req,
      _static_form_app_renderer.renderBlobAdminAssociations(engine.runtimeSubsystem, _query_values(req), _blob_admin_request_properties(req)),
      Some("admin.associations"),
      Some("index")
    )

  private def _blob_admin_association_attach(req: HRequest[IO]): IO[HResponse[IO]] =
    for {
      form <- _to_form_record(req)
      response <- _blob_admin_page(
        req,
        _static_form_app_renderer.renderBlobAdminAssociationAttachResult(engine.runtimeSubsystem, form.asMap.map { case (k, v) => k -> v.toString }, _blob_admin_request_properties(req)),
        Some("admin.associations"),
        Some("attach")
      )
    } yield response

  private def _blob_admin_association_detach(req: HRequest[IO]): IO[HResponse[IO]] =
    for {
      form <- _to_form_record(req)
      response <- _blob_admin_page(
        req,
        _static_form_app_renderer.renderBlobAdminAssociationDetachResult(engine.runtimeSubsystem, form.asMap.map { case (k, v) => k -> v.toString }, _blob_admin_request_properties(req)),
        Some("admin.associations"),
        Some("detach")
      )
    } yield response

  private def _admin_associations(req: HRequest[IO]): IO[HResponse[IO]] =
    _admin_page(
      req,
      _static_form_app_renderer.renderAdminAssociations(engine.runtimeSubsystem, _query_values(req), _admin_request_properties(req)),
      Some("associations"),
      Some("index")
    )

  private def _admin_association_attach(req: HRequest[IO]): IO[HResponse[IO]] =
    for {
      form <- _to_form_record(req)
      response <- _admin_page(
        req,
        _static_form_app_renderer.renderAdminAssociationAttachResult(engine.runtimeSubsystem, form.asMap.map { case (k, v) => k -> v.toString }, _admin_request_properties(req)),
        Some("associations"),
        Some("attach")
      )
    } yield response

  private def _admin_association_detach(req: HRequest[IO]): IO[HResponse[IO]] =
    for {
      form <- _to_form_record(req)
      response <- _admin_page(
        req,
        _static_form_app_renderer.renderAdminAssociationDetachResult(engine.runtimeSubsystem, form.asMap.map { case (k, v) => k -> v.toString }, _admin_request_properties(req)),
        Some("associations"),
        Some("detach")
      )
    } yield response

  private def _admin_tags(req: HRequest[IO]): IO[HResponse[IO]] =
    _admin_page(
      req,
      _static_form_app_renderer.renderAdminTags(engine.runtimeSubsystem, _query_values(req), _admin_request_properties(req)),
      Some("tags"),
      Some("index")
    )

  private def _admin_tag_create(req: HRequest[IO]): IO[HResponse[IO]] =
    for {
      form <- _to_form_record(req)
      response <- _admin_page(
        req,
        _static_form_app_renderer.renderAdminTagCreateResult(engine.runtimeSubsystem, form.asMap.map { case (k, v) => k -> v.toString }, _admin_request_properties(req)),
        Some("tags"),
        Some("create")
      )
    } yield response

  private def _admin_tag_update(req: HRequest[IO]): IO[HResponse[IO]] =
    for {
      form <- _to_form_record(req)
      response <- _admin_page(
        req,
        _static_form_app_renderer.renderAdminTagUpdateResult(engine.runtimeSubsystem, form.asMap.map { case (k, v) => k -> v.toString }, _admin_request_properties(req)),
        Some("tags"),
        Some("update")
      )
    } yield response

  private def _admin_tag_move(req: HRequest[IO]): IO[HResponse[IO]] =
    for {
      form <- _to_form_record(req)
      response <- _admin_page(
        req,
        _static_form_app_renderer.renderAdminTagMoveResult(engine.runtimeSubsystem, form.asMap.map { case (k, v) => k -> v.toString }, _admin_request_properties(req)),
        Some("tags"),
        Some("move")
      )
    } yield response

  private def _admin_tag_attach(req: HRequest[IO]): IO[HResponse[IO]] =
    for {
      form <- _to_form_record(req)
      response <- _admin_page(
        req,
        _static_form_app_renderer.renderAdminTagAttachResult(engine.runtimeSubsystem, form.asMap.map { case (k, v) => k -> v.toString }, _admin_request_properties(req)),
        Some("tags"),
        Some("attach")
      )
    } yield response

  private def _admin_tag_detach(req: HRequest[IO]): IO[HResponse[IO]] =
    for {
      form <- _to_form_record(req)
      response <- _admin_page(
        req,
        _static_form_app_renderer.renderAdminTagDetachResult(engine.runtimeSubsystem, form.asMap.map { case (k, v) => k -> v.toString }, _admin_request_properties(req)),
        Some("tags"),
        Some("detach")
      )
    } yield response

  private def _app_tag_page(
    req: HRequest[IO],
    page: org.goldenport.Consequence[StaticFormAppRenderer.Page],
    operation: Option[String]
  ): IO[HResponse[IO]] =
    page match {
      case org.goldenport.Consequence.Success(p) =>
        _html(p, Some("tag"))
      case org.goldenport.Consequence.Failure(conclusion) =>
        val error = StructuredHttpError.fromConclusion(
          conclusion,
          req.uri.path.renderString,
          req.method.name,
          _operation_mode,
          component = Some("tag"),
          service = Some("tags"),
          operation = operation
        )
        _web_error_response(Some("tag"), error)
    }

  private def _app_tag_request_properties(
    req: HRequest[IO]
  ): Vector[(String, String)] = {
    val subject = _web_authorization_subject_from_session(req)
    val authenticated = subject.exists(_.authenticated)
    val capabilities = subject.map(_.normalized.capabilities.toVector.sorted.mkString(",")).getOrElse("")
    val session =
      if (authenticated)
        _session_id_(req).map("x-textus-session" -> _).toVector
      else
        Vector.empty
    Vector(
      "pageContext.session.authenticated" -> authenticated.toString,
      "pageContext.session.loginHidden" -> (if (authenticated) "hidden" else ""),
      "pageContext.session.signupHidden" -> (if (authenticated) "hidden" else ""),
      "pageContext.session.logoutHidden" -> (if (authenticated) "" else "hidden"),
      "pageContext.session.displayName" -> "",
      "pageContext.session.cookieName" -> _session_cookie_name,
      "pageContext.security.capabilities" -> capabilities
    ) ++ session
  }

  private def _app_tags(req: HRequest[IO]): IO[HResponse[IO]] =
    _app_tag_page(
      req,
      _static_form_app_renderer.renderAppTags(engine.runtimeSubsystem, _query_values(req), _app_tag_request_properties(req)),
      Some("index")
    )

  private def _app_tag_create(req: HRequest[IO]): IO[HResponse[IO]] =
    for {
      form <- _to_form_record(req)
      response <- _app_tag_page(
        req,
        _static_form_app_renderer.renderAppTagCreateResult(engine.runtimeSubsystem, form.asMap.map { case (k, v) => k -> v.toString }, _app_tag_request_properties(req)),
        Some("create")
      )
    } yield response

  private def _app_tag_update(req: HRequest[IO]): IO[HResponse[IO]] =
    for {
      form <- _to_form_record(req)
      response <- _app_tag_page(
        req,
        _static_form_app_renderer.renderAppTagUpdateResult(engine.runtimeSubsystem, form.asMap.map { case (k, v) => k -> v.toString }, _app_tag_request_properties(req)),
        Some("update")
      )
    } yield response

  private def _app_tag_move(req: HRequest[IO]): IO[HResponse[IO]] =
    for {
      form <- _to_form_record(req)
      response <- _app_tag_page(
        req,
        _static_form_app_renderer.renderAppTagMoveResult(engine.runtimeSubsystem, form.asMap.map { case (k, v) => k -> v.toString }, _app_tag_request_properties(req)),
        Some("move")
      )
    } yield response

  private def _blob_admin_store(req: HRequest[IO]): IO[HResponse[IO]] =
    _blob_admin_page(
      req,
      _static_form_app_renderer.renderBlobAdminStore(engine.runtimeSubsystem, _blob_admin_request_properties(req)),
      Some("admin.store"),
      Some("index")
    )

  private def _blob_content(req: HRequest[IO], id: String): IO[HResponse[IO]] = {
    val request = org.goldenport.protocol.Request.of(
      component = BuiltinComponentIdentity.BLOB.name,
      service = "blob",
      operation = "read_blob",
      properties = List(org.goldenport.protocol.Property("id", id, None)) ++
        _session_id_(req).map(x => org.goldenport.protocol.Property("x-textus-session", x, None)).toList
    )
    engine.runtimeSubsystem.executeWithExecutionResponse(request) match {
      case Consequence.Success(result) =>
        result.response match {
          case org.goldenport.protocol.operation.OperationResponse.Http(response) =>
            if (_blob_if_none_match(req, response)) {
              RuntimeDashboardMetrics.recordBlobOperation("content", error = false)
              IO.pure(_blob_not_modified_response(response, result.metadata, result.executionResponse))
            }
            else
              _blob_content_response(req, response, result.metadata, result.executionResponse)
          case other =>
            RuntimeDashboardMetrics.recordBlobOperation("content", error = true, diagnosticKey = Some(ConclusionDiagnostics.unknown.diagnosticKey), diagnosticRecord = Some(ConclusionDiagnostics.unknown.toRecord))
            _web_error_response(Some("blob"), HStatus.InternalServerError, s"Blob content operation returned ${other.show}", req.uri.path.renderString)
        }
      case Consequence.Failure(conclusion) =>
        val status = HStatus.fromInt(conclusion.status.webCode.code).getOrElse(HStatus.InternalServerError)
        val classification = ConclusionDiagnostics.classify(conclusion)
        RuntimeDashboardMetrics.recordBlobOperation("content", error = true, diagnosticKey = Some(classification.diagnosticKey), diagnosticRecord = Some(classification.toRecord))
        _web_error_response(Some("blob"), conclusion, req.uri.path.renderString, req.method.name)
    }
  }

  private def _blob_if_none_match(
    req: HRequest[IO],
    response: HttpResponse
  ): Boolean =
    response.headerValue("ETag").exists { etag =>
      req.headers.get(CIString("If-None-Match")).exists(_.exists(h => _blob_etag_matches(h.value, etag)))
    }

  private def _blob_etag_matches(
    requestvalue: String,
    etag: String
  ): Boolean =
    requestvalue.split(",").iterator.map(_.trim).exists(x => x == "*" || x == etag)

  private def _blob_not_modified_response(
    response: HttpResponse,
    metadata: RuntimeContext.ExecutionMetadata,
    executionresponse: Option[RuntimeContext.ExecutionResponseMetadata]
  ): HResponse[IO] =
    _blob_cache_headers(
      Http4sHttpServer._with_execution_metadata_headers(HResponse[IO](HStatus.NotModified), metadata, executionresponse),
      response,
      Vector("ETag", "Last-Modified", "Cache-Control", "X-Content-Type-Options")
    )

  private def _blob_content_response(
    req: HRequest[IO],
    response: HttpResponse,
    metadata: RuntimeContext.ExecutionMetadata,
    executionresponse: Option[RuntimeContext.ExecutionResponseMetadata]
  ): IO[HResponse[IO]] =
    response.getBinary match {
      case Some(binary) if response.code < 400 =>
        val mime = MediaType.parse(response.mime.value).fold(_ => MediaType.application.`octet-stream`, identity)
        val charset: Option[org.http4s.Charset] =
          response.charset.map(c => org.http4s.Charset.fromNioCharset(c))
        val base = Http4sHttpServer._with_execution_metadata_headers(HResponse[IO](HStatus.Ok), metadata, executionresponse)
          .withBodyStream(fs2.io.readInputStream(IO(binary.openInputStream()), 8192, closeAfterUse = true))
          .withContentType(`Content-Type`(mime, charset))
        RuntimeDashboardMetrics.recordBlobOperation("content", error = false)
        IO.pure(
          _blob_cache_headers(
            base,
            response,
            Vector("ETag", "Last-Modified", "Content-Length", "Cache-Control", "X-Content-Type-Options")
          )
            .putHeaders(Header.Raw(CIString("Content-Disposition"), _blob_content_disposition(req, response)))
        )
      case _ =>
        RuntimeDashboardMetrics.recordBlobOperation(
          "content",
          error = response.code >= 400,
          diagnosticKey = if (response.code >= 400) Some(ConclusionDiagnostics.unknown.diagnosticKey) else None,
          diagnosticRecord = if (response.code >= 400) Some(Http4sHttpServer.fallbackHttpDiagnosticRecord(response.code)) else None
        )
        _to_http_response_with_metadata(response, Some(req), Some("blob"), Some("blob"), Some("read_blob"), metadata, executionresponse)
    }

  private def _blob_cache_headers(
    out: HResponse[IO],
    response: HttpResponse,
    names: Vector[String]
  ): HResponse[IO] =
    names.
      flatMap(name => response.headerValue(name).map(value => Header.Raw(CIString(name), value))).
      foldLeft(out)((z, h) => z.putHeaders(h))

  private def _blob_content_disposition(
    req: HRequest[IO],
    response: HttpResponse
  ): String = {
    val base = response.headerValue("Content-Disposition").getOrElse("inline")
    val disposition =
      if (_query_values(req).get("download").exists(_.equalsIgnoreCase("true")))
        "attachment"
      else
        "inline"
    base.replaceFirst("(?i)^(inline|attachment)", disposition)
  }

  private def _blob_admin_page(
    req: HRequest[IO],
    page: org.goldenport.Consequence[StaticFormAppRenderer.Page],
    service: Option[String],
    operation: Option[String]
  ): IO[HResponse[IO]] =
    page match {
      case org.goldenport.Consequence.Success(p) =>
        _html(p, Some("blob"))
      case org.goldenport.Consequence.Failure(conclusion) =>
        val error = StructuredHttpError.fromConclusion(
          conclusion,
          req.uri.path.renderString,
          req.method.name,
          _operation_mode,
          component = Some("blob"),
          service = service,
          operation = operation
        )
        _web_error_response(Some("blob"), error)
    }

  private def _admin_page(
    req: HRequest[IO],
    page: org.goldenport.Consequence[StaticFormAppRenderer.Page],
    service: Option[String],
    operation: Option[String]
  ): IO[HResponse[IO]] =
    page match {
      case org.goldenport.Consequence.Success(p) =>
        _html(p, Some("admin"))
      case org.goldenport.Consequence.Failure(conclusion) =>
        val error = StructuredHttpError.fromConclusion(
          conclusion,
          req.uri.path.renderString,
          req.method.name,
          _operation_mode,
          component = Some("admin"),
          service = service,
          operation = operation
        )
        _web_error_response(Some("admin"), error)
    }

  private def _admin_request_properties(
    req: HRequest[IO]
  ): Vector[(String, String)] =
    _session_id_(req).map("x-textus-session" -> _).toVector

  private def _blob_admin_request_properties(
    req: HRequest[IO]
  ): Vector[(String, String)] =
    _session_id_(req).map("x-textus-session" -> _).toVector

  private def _system_manual(): IO[HResponse[IO]] =
    _html(_static_form_app_renderer.renderSystemManual(engine.runtimeSubsystem))

  private def _system_document(): IO[HResponse[IO]] =
    _html(_static_form_app_renderer.renderSystemDocument(engine.runtimeSubsystem))

  private def _runtime_landing(): IO[HResponse[IO]] =
    _html(_static_form_app_renderer.renderRuntimeLanding(engine.runtimeSubsystem, engine.webDescriptor))

  private def _system_manual_openapi(): IO[HResponse[IO]] =
    IO.pure(
      HResponse[IO](HStatus.Ok)
        .withEntity(OpenApiProjector.forSubsystem(engine.runtimeSubsystem))
        .withContentType(`Content-Type`(MediaType.application.json, Some(Charset.`UTF-8`)))
    )

  private def _system_job(
    req: org.http4s.Request[IO],
    jobid: String
  ): IO[HResponse[IO]] = {
    val res = _dispatch_operation(
      BuiltinComponentIdentity.JOB_CONTROL.name,
      "job",
      "get_job_status",
      HttpRequest.fromPath(
        method = HttpRequest.POST,
        path = s"/${BuiltinComponentIdentity.JOB_CONTROL.name}/job/get_job_status",
        query = Record.empty,
        header = _request_header_record(req),
        form = Record.data("id" -> jobid)
      )
    )
    if (res.code >= 200 && res.code < 400)
      _html(_static_form_app_renderer.renderSystemJobTicket(jobid))
    else
      _html_status(_static_form_app_renderer.renderSystemJobResult(jobid, res), HStatus.fromInt(res.code).getOrElse(HStatus.Forbidden))
  }

  private def _system_job_await(
    req: org.http4s.Request[IO],
    jobid: String
  ): IO[HResponse[IO]] =
    JobId.parse(jobid).toOption match {
      case Some(id) =>
        _request_execution_context(req, Some(BuiltinComponentIdentity.JOB_CONTROL.name)) match {
          case Consequence.Success(ctx) =>
            given ExecutionContext = ctx
            _job_experience_service.get(id, JobExperienceScope.Mine(None)) match {
              case Consequence.Success(_) => _system_job_await_admitted(req, jobid)
              case Consequence.Failure(_) => _job_experience_error(Some("system"), "/web/system/jobs")
            }
          case Consequence.Failure(_) => _job_experience_error(Some("system"), "/web/system/jobs")
        }
      case None => _job_experience_error(Some("system"), "/web/system/jobs")
    }

  private def _system_job_await_admitted(
    req: org.http4s.Request[IO],
    jobid: String
  ): IO[HResponse[IO]] = {
    val res = _dispatch_operation(
      BuiltinComponentIdentity.JOB_CONTROL.name,
      "job",
      "await_job_result",
      HttpRequest.fromPath(
        method = HttpRequest.POST,
        path = s"/${BuiltinComponentIdentity.JOB_CONTROL.name}/job/await_job_result",
        query = Record.empty,
        header = _request_header_record(req),
        form = Record.data("id" -> jobid)
      )
    )
    _job_experience_private(_html_status(_static_form_app_renderer.renderSystemJobResult(jobid, res), HStatus.fromInt(res.code).getOrElse(HStatus.Ok)))
  }

  private def _job_experience_list(
    req: org.http4s.Request[IO],
    scope: JobExperienceScope,
    app: Option[String]
  ): IO[HResponse[IO]] =
    _job_experience_execution(req) match {
      case Consequence.Success((ctx, locale)) =>
        given ExecutionContext = ctx
        val readscope = _job_experience_read_scope(scope)
        val values = _query_values(req)
        JobExperienceQueryCodec.parse(
          None,
          readscope.applicationOption,
          values.get("persistentOnly"),
          values.get("status"),
          values.get("origin"),
          values.get("limit"),
          values.get("cursor"),
          Some(_job_experience_scope_name(readscope))
        ).flatMap(query => _job_experience_service.list(query, Some(locale))) match {
          case Consequence.Success(page) =>
            _job_experience_private(_html(StaticFormAppRenderer.Page(JobExperienceWebRenderer.list(page, readscope, _job_experience_filters(values))), app))
          case Consequence.Failure(_) =>
            _job_experience_error(app, JobExperienceWebSupport.listPath(readscope))
        }
      case Consequence.Failure(_) =>
        _job_experience_error(app, JobExperienceWebSupport.listPath(scope))
    }

  private def _job_experience_detail(
    req: org.http4s.Request[IO],
    jobid: String,
    scope: JobExperienceScope,
    app: Option[String]
  ): IO[HResponse[IO]] =
    JobId.parse(jobid).toOption match {
      case Some(id) =>
        _job_experience_execution(req) match {
          case Consequence.Success((ctx, locale)) =>
            given ExecutionContext = ctx
            val readscope = _job_experience_read_scope(scope)
            _job_experience_service.get(id, readscope, Some(locale)) match {
              case Consequence.Success(view) =>
                val csrf = _web_csrf_context(req)
                _job_experience_private(_html(_with_csrf_cookie(StaticFormAppRenderer.Page(JobExperienceWebRenderer.detail(view, readscope, csrf.token)), csrf), app))
              case Consequence.Failure(_) =>
                _job_experience_error(app, JobExperienceWebSupport.listPath(readscope))
            }
          case Consequence.Failure(_) =>
            _job_experience_error(app, JobExperienceWebSupport.listPath(scope))
        }
      case None => _job_experience_error(app, JobExperienceWebSupport.listPath(scope))
    }

  private def _job_experience_notifications(
    req: org.http4s.Request[IO],
    application: Option[String],
    app: Option[String]
  ): IO[HResponse[IO]] =
    _job_experience_execution(req) match {
      case Consequence.Success((ctx, _)) =>
        val values = _query_values(req)
        JobExperienceQueryCodec.parseNotifications(application, values.get("unreadOnly"), values.get("limit"), values.get("cursor")) match {
          case Consequence.Success(query) =>
            UserNotificationInboxRuntime.list(ctx, query.application, query.unreadOnly, query.limit, query.cursor) match {
              case Consequence.Success(page) =>
                val csrf = _web_csrf_context(req)
                _job_experience_private(_html(_with_csrf_cookie(StaticFormAppRenderer.Page(JobExperienceWebRenderer.notifications(page, query.application, _job_notification_filters(values), csrf.token)), csrf), app))
              case Consequence.Failure(_) =>
                _job_experience_private(_html_status(StaticFormAppRenderer.Page(JobExperienceWebRenderer.error("Notifications are unavailable.", JobExperienceWebSupport.listPath(JobExperienceScope.Mine(application)))), HStatus.NotFound))
            }
          case Consequence.Failure(_) =>
            _job_experience_private(_html_status(StaticFormAppRenderer.Page(JobExperienceWebRenderer.error("Notifications are unavailable.", JobExperienceWebSupport.listPath(JobExperienceScope.Mine(application)))), HStatus.NotFound))
        }
      case Consequence.Failure(_) =>
        _job_experience_private(_html_status(StaticFormAppRenderer.Page(JobExperienceWebRenderer.error("Notifications are unavailable.", JobExperienceWebSupport.listPath(JobExperienceScope.Mine(application)))), HStatus.NotFound))
    }

  private def _job_experience_read_scope(scope: JobExperienceScope)(using ctx: ExecutionContext): JobExperienceScope =
    if (scope == JobExperienceScope.Operator && !ctx.security.hasAnyCapability(Set("job_admin", "content_admin")))
      JobExperienceScope.Audit
    else
      scope

  private def _job_experience_scope_name(scope: JobExperienceScope): String = scope match {
    case JobExperienceScope.Mine(_) => "mine"
    case JobExperienceScope.Application(_) => "application"
    case JobExperienceScope.Operator => "operator"
    case JobExperienceScope.Audit => "audit"
  }

  private def _job_experience_error(
    app: Option[String],
    back: String
  ): IO[HResponse[IO]] =
    _job_experience_private(_html_status(StaticFormAppRenderer.Page(JobExperienceWebRenderer.error("The Job was not found or is not available.", back)), HStatus.NotFound))

  private def _job_experience_private(
    response: IO[HResponse[IO]]
  ): IO[HResponse[IO]] =
    response.map(_.putHeaders(Header.Raw(CIString("Cache-Control"), "private, no-store")))

  private def _job_experience_web_enabled(
    app: String,
    path: Vector[String]
  ): Boolean =
    engine.webDescriptor.isAppEnabled(app, path)

  private def _job_experience_execution(
    req: org.http4s.Request[IO]
  ): Consequence[(ExecutionContext, java.util.Locale)] = {
    val values = _query_values(req)
    _static_request_execution_context(req, Some(BuiltinComponentIdentity.JOB_CONTROL.name)).flatMap { resolved =>
      WebExecutionRuntimeProjection.resolve(
        resolved.resolution,
        resolved.executioncontext,
        WebExecutionRuntimeRequest(
          displayLocale = values.get("lang").orElse(values.get("locale")),
          displayTimezone = values.get("timezone").orElse(values.get("timeZone")),
          acceptLanguage = _request_header_value(req, "Accept-Language")
        )
      ).map(projection => (resolved.executioncontext, java.util.Locale.forLanguageTag(projection.locale)))
    }
  }

  private def _job_experience_filters(values: Map[String, String]): Map[String, String] =
    Vector("persistentOnly", "status", "origin", "limit").flatMap { name =>
      values.get(name).map(name -> _)
    }.toMap

  private def _job_notification_filters(values: Map[String, String]): Map[String, String] =
    Vector("unreadOnly", "limit").flatMap { name =>
      values.get(name).map(name -> _)
    }.toMap

  private def _application_jobs(
    req: org.http4s.Request[IO],
    app: String
  ): IO[HResponse[IO]] =
    _request_execution_context(req) match {
      case Consequence.Success(ctx) =>
        given ExecutionContext = ctx
        val jobs = _visible_application_jobs(app)
          .take(100)
        _session_id_(req).foreach { sessionid =>
          _application_job_seen_at.update((sessionid, NamingConventions.toNormalizedSegment(app)), Instant.now)
        }
        _html_in_app_shell(req, app, Vector("jobs"), _static_form_app_renderer.renderApplicationJobs(app, jobs))
      case Consequence.Failure(conclusion) =>
        val error = StructuredHttpError.fromConclusion(
          conclusion,
          req.uri.path.renderString,
          req.method.name,
          _operation_mode,
          component = Some(app),
          service = Some("jobs"),
          operation = Some("index")
        )
        _html_status(_static_form_app_renderer.renderStructuredErrorPage(Some(app), error), _http_status(error))
    }

  private def _app_tags_in_shell(
    req: org.http4s.Request[IO],
    app: String
  ): IO[HResponse[IO]] =
    _static_form_app_renderer.renderAppTags(engine.runtimeSubsystem, _query_values(req), _app_tag_request_properties(req)) match {
      case Consequence.Success(page) =>
        _html_in_app_shell(req, app, Vector("tags"), page)
      case Consequence.Failure(conclusion) =>
        _web_error_response(Some(app), conclusion, s"/web/${app}/tags")
    }

  private def _app_tag_create_in_shell(
    req: org.http4s.Request[IO],
    app: String
  ): IO[HResponse[IO]] =
    for {
      form <- _to_form_record(req)
      response <- _app_tag_result_in_shell(
        req,
        app,
        "create",
        _static_form_app_renderer.renderAppTagCreateResult(engine.runtimeSubsystem, form.asMap.map { case (k, v) => k -> v.toString }, _app_tag_request_properties(req))
      )
    } yield response

  private def _app_tag_update_in_shell(
    req: org.http4s.Request[IO],
    app: String
  ): IO[HResponse[IO]] =
    for {
      form <- _to_form_record(req)
      response <- _app_tag_result_in_shell(
        req,
        app,
        "update",
        _static_form_app_renderer.renderAppTagUpdateResult(engine.runtimeSubsystem, form.asMap.map { case (k, v) => k -> v.toString }, _app_tag_request_properties(req))
      )
    } yield response

  private def _app_tag_move_in_shell(
    req: org.http4s.Request[IO],
    app: String
  ): IO[HResponse[IO]] =
    for {
      form <- _to_form_record(req)
      response <- _app_tag_result_in_shell(
        req,
        app,
        "move",
        _static_form_app_renderer.renderAppTagMoveResult(engine.runtimeSubsystem, form.asMap.map { case (k, v) => k -> v.toString }, _app_tag_request_properties(req))
      )
    } yield response

  private def _app_tag_result_in_shell(
    req: org.http4s.Request[IO],
    app: String,
    operation: String,
    page: Consequence[StaticFormAppRenderer.Page]
  ): IO[HResponse[IO]] =
    page match {
      case Consequence.Success(p) =>
        _html_in_app_shell(req, app, Vector("tags"), p)
      case Consequence.Failure(conclusion) =>
        val error = StructuredHttpError.fromConclusion(
          conclusion,
          req.uri.path.renderString,
          req.method.name,
          _operation_mode,
          component = Some(app),
          service = Some("tags"),
          operation = Some(operation)
        )
        _web_error_response(Some(app), error)
    }

  private def _app_notifications_in_shell(
    req: org.http4s.Request[IO],
    app: String
  ): IO[HResponse[IO]] =
    _web_app_static_html_content(Some("textus-user-notification"), "notifications", Vector.empty) match {
      case Some(content) =>
        val expanded = _web_operation_result_inline_content(Some(req), "textus-user-notification", "notifications", Vector.empty, content)
        _html_in_app_shell(req, app, Vector("notifications"), StaticFormAppRenderer.Page(expanded))
      case None =>
        _web_error_response(
          Some(app),
          HStatus.NotFound,
          "Notification Web app page not found",
          s"/web/${app}/notifications"
        )
    }

  private def _application_job(
    req: org.http4s.Request[IO],
    app: String,
    jobid: String
  ): IO[HResponse[IO]] =
    JobId.parse(jobid).toOption match {
      case Some(id) =>
        _request_execution_context(req) match {
          case Consequence.Success(ctx) =>
            given ExecutionContext = ctx
            engine.runtimeSubsystem.jobEngine.queryVisible(id).toOption.flatten.filter(_job_belongs_to_app(_, app)) match {
              case Some(model) =>
                _html(_static_form_app_renderer.renderApplicationJob(app, model), Some(app))
              case None =>
                _html_status(_static_form_app_renderer.renderStructuredErrorPage(Some(app), StructuredHttpError.fromMessage(
                  s"job not found: $jobid",
                  HStatus.NotFound.code,
                  req.uri.path.renderString,
                  req.method.name,
                  _operation_mode,
                  component = Some(app),
                  service = Some("jobs"),
                  operation = Some(jobid)
                )), HStatus.NotFound)
            }
          case Consequence.Failure(conclusion) =>
            val error = StructuredHttpError.fromConclusion(
              conclusion,
              req.uri.path.renderString,
              req.method.name,
              _operation_mode,
              component = Some(app),
              service = Some("jobs"),
              operation = Some(jobid)
            )
            _html_status(_static_form_app_renderer.renderStructuredErrorPage(Some(app), error), _http_status(error))
        }
      case None =>
        _html_status(_static_form_app_renderer.renderStructuredErrorPage(Some(app), StructuredHttpError.fromMessage(
          s"invalid job id: $jobid",
          HStatus.BadRequest.code,
          req.uri.path.renderString,
          req.method.name,
          _operation_mode,
          component = Some(app),
          service = Some("jobs"),
          operation = Some(jobid)
        )), HStatus.BadRequest)
    }

  private def _job_belongs_to_app(
    model: org.goldenport.cncf.job.JobQueryReadModel,
    app: String
  ): Boolean = {
    val expected = NamingConventions.toNormalizedSegment(app)
    val params = model.debug.parameters
    params.get("web.application-job").contains("true") &&
      params.get("web.app").exists(x => NamingConventions.toNormalizedSegment(x) == expected)
  }

  private def _component_manual(app: String): IO[HResponse[IO]] =
    _static_form_app_renderer.renderComponentManual(engine.runtimeSubsystem, app) match {
      case Some(p) => _html(p)
      case None => IO.pure(HResponse[IO](HStatus.NotFound).withEntity("Component specification not found"))
    }

  private def _component_document(app: String): IO[HResponse[IO]] =
    _static_form_app_renderer.renderComponentDocument(
      engine.runtimeSubsystem,
      app,
      _component_document_entries(app)
    ) match {
      case Some(p) => _html(p)
      case None => IO.pure(HResponse[IO](HStatus.NotFound).withEntity("Component document not found"))
    }

  private def _component_manual_service(
    app: String,
    service: String
  ): IO[HResponse[IO]] =
    _static_form_app_renderer.renderComponentManualService(engine.runtimeSubsystem, app, service) match {
      case Some(p) => _html(p)
      case None => IO.pure(HResponse[IO](HStatus.NotFound).withEntity("Service specification not found"))
    }

  private def _component_manual_operation(
    app: String,
    service: String,
    operation: String
  ): IO[HResponse[IO]] =
    _static_form_app_renderer.renderComponentManualOperation(engine.runtimeSubsystem, app, service, operation) match {
      case Some(p) => _html(p)
      case None => IO.pure(HResponse[IO](HStatus.NotFound).withEntity("Operation specification not found"))
    }

  private def _component_document_asset(
    app: String,
    documentpath: Vector[String]
  ): IO[HResponse[IO]] =
    if (!_component_exists(app))
      IO.pure(HResponse[IO](HStatus.NotFound).withEntity("Component document not found"))
    else if (!_safe_document_path(documentpath))
      IO.pure(HResponse[IO](HStatus.BadRequest).withEntity("Invalid component document path"))
    else
      _component_document_content(app, documentpath) match {
        case Some((content, mediaType)) =>
          _asset_response(content, mediaType)
        case None =>
          IO.pure(HResponse[IO](HStatus.NotFound).withEntity("Component document not found"))
      }

  private[http] def _web_app_asset(
    componentname: String,
    webappname: String,
    assetname: String
  ): IO[HResponse[IO]] =
    _web_app_asset(componentname, webappname, Vector(assetname))

  private[http] def _web_app_asset(
    componentname: String,
    webappname: String,
    assetpath: Vector[String]
  ): IO[HResponse[IO]] =
    if (!_component_exists(componentname))
      IO.pure(HResponse[IO](HStatus.NotFound).withEntity("Component Web app asset not found"))
    else if (!_safe_asset_path(assetpath))
      IO.pure(HResponse[IO](HStatus.BadRequest).withEntity("Invalid Web app asset path"))
    else
      _web_app_asset_content(Some(componentname), webappname, assetpath) match {
        case Some((content, mediaType)) =>
          _asset_response(content, mediaType)
        case None =>
          IO.pure(HResponse[IO](HStatus.NotFound).withEntity("Component Web app asset not found"))
      }

  private[http] def _web_global_asset(
    assetname: String
  ): IO[HResponse[IO]] =
    _web_global_asset(Vector(assetname))

  private[http] def _web_global_asset(
    assetpath: Vector[String]
  ): IO[HResponse[IO]] =
    if (!_safe_asset_path(assetpath))
      IO.pure(HResponse[IO](HStatus.BadRequest).withEntity("Invalid Web asset path"))
    else
      _web_global_asset_content(assetpath) match {
        case Some((content, mediaType)) =>
          _asset_response(content, mediaType)
        case None =>
          IO.pure(HResponse[IO](HStatus.NotFound).withEntity("Web asset not found"))
      }

  private[http] def _web_route_alias(
    req: org.http4s.Request[IO],
    path: Vector[String]
  ): IO[Option[HResponse[IO]]] =
    engine.webDescriptor.webRouteFor(path) match {
      case Some(route) =>
        engine.webDescriptor.appKind(route.target.normalizedApp).map(_.toLowerCase) match {
          case Some("static-form") if route.remainingPath.isEmpty =>
            if (_web_app_static_html_content(Some(route.target.component), route.target.normalizedApp, Vector.empty).nonEmpty)
              _component_web_app(
                route.target.component,
                route.target.normalizedApp,
                Vector.empty,
                Some(req)
              ).map(Some(_))
            else
              _web_error_response(
                Some(route.target.normalizedApp),
                HStatus.NotFound,
                "Web app route not found",
                req.uri.path.renderString
              ).map(Some(_))
          case Some("static-form") =>
            _component_web_app(
              route.target.component,
              route.target.normalizedApp,
              route.remainingPath,
              Some(req)
            ).map(Some(_))
          case _ =>
            _component_web_app(
              route.target.component,
              route.target.normalizedApp,
              route.remainingPath,
              Some(req)
            ).map(Some(_))
        }
      case None =>
        IO.pure(None)
    }

  private[http] def _web_route_alias_asset(
    app: String,
    assetname: String
  ): IO[HResponse[IO]] =
    _web_route_alias_asset(app, Vector(assetname))

  private[http] def _web_route_alias_asset(
    app: String,
    assetpath: Vector[String]
  ): IO[HResponse[IO]] =
    engine.webDescriptor.webRouteFor(Vector("web", app)) match {
      case Some(route) if route.remainingPath.isEmpty =>
        _web_app_asset(route.target.component, route.target.normalizedApp, assetpath)
      case _ =>
        IO.pure(HResponse[IO](HStatus.NotFound).withEntity("Web app asset not found"))
    }

  private def _web_application_entry(
    req: org.http4s.Request[IO]
  ): IO[HResponse[IO]] =
    WebApplicationEntryPolicy.resolve(
      engine.webDescriptor,
      engine.runtimeSubsystem.descriptor,
      _web_application_component_owner
    ) match {
      case WebApplicationEntryPolicy.Selected(app, component, _) =>
        _component_web_app(component, app.normalizedName, Vector.empty, Some(req))
      case WebApplicationEntryPolicy.NoApplication =>
        IO.pure(_temporary_redirect(_redirect_target_with_query(req, "/web/system/dashboard")))
      case WebApplicationEntryPolicy.Error(message) =>
        _web_error_response(None, HStatus.InternalServerError, message, req.uri.path.renderString)
    }

  private def _web_application_component_owner: Option[String] =
    engine.runtimeSubsystem.components
      .map(_.componentId.localId.value())
      .map(org.goldenport.cncf.naming.NamingConventions.toNormalizedSegment)
      .find(component => engine.webDescriptor.apps.exists(app =>
        _web_app_static_html_content(Some(component), app.normalizedName, Vector.empty).nonEmpty
      ))

  private[http] def _component_web_app(
    componentname: String,
    webappname: String,
    page: Vector[String],
    req: Option[org.http4s.Request[IO]] = None
  ): IO[HResponse[IO]] =
    if (!_component_exists(componentname))
      IO.pure(HResponse[IO](HStatus.NotFound).withEntity("Component Web app not found"))
    else
      _web_app_static_html_content(Some(componentname), webappname, page) match {
        case Some(content) =>
          val expanded = _web_operation_result_inline_content(req, componentname, webappname, page, content)
          _web_app_static_page(Some(componentname), webappname, page, expanded, req) match {
            case Consequence.Success(page) =>
              _html_content(req, page, Some(webappname), Some(componentname))
            case Consequence.Failure(conclusion) =>
              _web_error_response(
                Some(webappname),
                conclusion,
                s"/web/${componentname}/${webappname}${page.map(p => s"/${p}").mkString}"
              )
          }
        case None =>
          _web_error_response(
            Some(webappname),
            HStatus.NotFound,
            "Component Web app page not found",
            s"/web/${componentname}/${webappname}${page.map(p => s"/${p}").mkString}"
          )
      }

  private final case class WebOperationResultWidget(
    component: String,
    service: String,
    operation: String,
    values: Map[String, String],
    label: Option[String],
    capability: Option[String],
    capabilitypolicy: String,
    template: Option[String]
  )

  private def _web_operation_result_widget(
    attrs: String,
    template: Option[String]
  ): Option[WebOperationResultWidget] = {
    val parsed = _web_widget_attrs(attrs)
    for {
      component <- parsed.get("component").orElse(parsed.get("app")).map(_.trim).filter(_.nonEmpty)
      service <- parsed.get("service").map(_.trim).filter(_.nonEmpty)
      operation <- parsed.get("operation").map(_.trim).filter(_.nonEmpty)
    } yield {
      val reserved = Set(
        "component",
        "app",
        "service",
        "operation",
        "debug-label",
        "debugLabel",
        "data-textus-capability",
        "data-textus-capability-policy",
        "data-textus-capability-mode"
      )
      WebOperationResultWidget(
        component,
        service,
        operation,
        parsed.filterNot { case (key, _) => reserved.contains(key) },
        parsed.get("debug-label").orElse(parsed.get("debugLabel")),
        parsed.get("data-textus-capability"),
        parsed.getOrElse("data-textus-capability-policy", "subject"),
        template.map(_.trim).filter(_.nonEmpty)
      )
    }
  }

  private def _web_operation_result_inline_content(
    req: Option[org.http4s.Request[IO]],
    ownercomponentname: String,
    webappname: String,
    page: Vector[String],
    content: String
  ): String = {
    val closed = """(?s)<textus(?::operation-result|-operation-result)\b([^>]*)>(.*?)</textus(?::operation-result|-operation-result)>""".r
    val selfclosing = """(?s)<textus(?::operation-result|-operation-result)\b([^>]*)/>""".r
    val withclosed = closed.replaceAllIn(content, m =>
      java.util.regex.Matcher.quoteReplacement(
        _web_operation_result_widget(m.group(1), Some(m.group(2)))
          .map(_web_operation_result_inline_fragment(req, ownercomponentname, webappname, page, _))
          .getOrElse(_web_inline_error("Static Form operation-result is missing component, service, or operation"))
      )
    )
    selfclosing.replaceAllIn(withclosed, m =>
      java.util.regex.Matcher.quoteReplacement(
        _web_operation_result_widget(m.group(1), None)
          .map(_web_operation_result_inline_fragment(req, ownercomponentname, webappname, page, _))
          .getOrElse(_web_inline_error("Static Form operation-result is missing component, service, or operation"))
      )
    )
  }

  private def _web_operation_result_inline_fragment(
    req: Option[org.http4s.Request[IO]],
    ownercomponentname: String,
    webappname: String,
    page: Vector[String],
    widget: WebOperationResultWidget
  ): String =
    req match {
      case Some(request) =>
        _web_operation_result_inline_fragment(request, ownercomponentname, webappname, page, widget)
      case None =>
        _web_inline_error("Static Form operation-result requires request context")
    }

  private def _web_operation_result_inline_fragment(
    req: org.http4s.Request[IO],
    ownercomponentname: String,
    webappname: String,
    page: Vector[String],
    widget: WebOperationResultWidget
  ): String = {
    val app = widget.component
    val service = widget.service
    val operation = widget.operation
    if (!_web_operation_result_capability_allowed(req, widget))
      ""
    else if (!_is_form_enabled(app, service, operation))
      _web_inline_error("Static Form operation-result operation not found")
    else if (!_is_web_authorized(app, service, operation, Some(req)))
      _web_inline_error("Static Form operation-result operation is not authorized")
    else {
      val queryvalues = _query_values(req)
      val values = widget.values ++ queryvalues
      val form = Record.create(values.toVector)
      val query = _query_record(req)
      val header = _web_operation_result_header(req, query, form, widget.label.getOrElse(s"${service}.${operation}"))
      _operation_dispatch_form(app, service, operation, form) match {
        case Consequence.Success(dispatchform) =>
          val result = _dispatch_operation_result(
            app,
            service,
            operation,
            HttpRequest.fromPath(
              method = HttpRequest.POST,
              path = s"/${app}/${service}/${operation}",
              query = query,
              header = header,
              form = dispatchform
            )
          )
          val res = result.response
          val continuation = _create_form_continuation(app, service, operation, form, res, _form_chunk_size(form))
          val resultvalues = values ++ _continuation_values(continuation)
          val properties = _form_result_properties(
            app,
            service,
            operation,
            result,
            resultvalues,
            _form_page_view_context_values(req, app, service, operation, resultvalues)
          )
          _static_form_app_renderer.renderFormResultFragment(
            properties,
            widget.template.getOrElse(_default_web_operation_result_inline_template)
          )
        case Consequence.Failure(conclusion) =>
          _web_inline_error(conclusion.display)
      }
    }
  }

  private def _web_operation_result_capability_allowed(
    req: org.http4s.Request[IO],
    widget: WebOperationResultWidget
  ): Boolean =
    widget.capability.map(_.trim).filter(_.nonEmpty) match {
      case None => true
      case Some(capability) =>
        val subject = _web_authorization_subject(Some(req), _operation_security_policy)
        widget.capabilitypolicy.trim.toLowerCase(java.util.Locale.ROOT) match {
          case "authenticated" | "login" | "session" => subject.authenticated
          case _ =>
            val normalizedcapability = org.goldenport.cncf.security.SecuritySubject.normalize(capability)
            subject.capabilities.map(org.goldenport.cncf.security.SecuritySubject.normalize).contains(normalizedcapability)
        }
    }

  private def _default_web_operation_result_inline_template: String =
    """<textus:operation-panel title="${operation.label}">
      |  <textus-error-panel source="error"></textus-error-panel>
      |  <textus:card-list source="result.body.data.records" title="title" subtitle="state" columns="record_id:Record,state:State,title:Title" empty="No records"></textus:card-list>
      |</textus:operation-panel>""".stripMargin

  private def _web_inline_error(
    message: String
  ): String =
    s"""<div class="alert alert-warning textus-inline-error" role="alert">${StaticFormAppLayout.escape(message)}</div>"""

  private def _web_widget_attrs(
    source: String
  ): Map[String, String] =
    """([A-Za-z0-9_.:-]+)\s*=\s*(?:"([^"]*)"|'([^']*)')""".r.findAllMatchIn(source).map { m =>
      m.group(1) -> Option(m.group(2)).getOrElse(m.group(3))
    }.toMap

  private def _web_operation_result_page(
    req: Option[org.http4s.Request[IO]],
    ownercomponentname: String,
    webappname: String,
    page: Vector[String],
    widget: WebOperationResultWidget
  ): IO[HResponse[IO]] =
    req match {
      case Some(request) =>
        _web_operation_result_page(request, ownercomponentname, webappname, page, widget)
      case None =>
        _web_error_response(
          Some(webappname),
          HStatus.InternalServerError,
          "Static Form operation-result requires request context",
          s"/web/${ownercomponentname}/${webappname}${page.map(p => s"/${p}").mkString}"
        )
    }

  private def _web_operation_result_page(
    req: org.http4s.Request[IO],
    ownercomponentname: String,
    webappname: String,
    page: Vector[String],
    widget: WebOperationResultWidget
  ): IO[HResponse[IO]] = {
    val app = widget.component
    val service = widget.service
    val operation = widget.operation
    if (!_is_form_enabled(app, service, operation))
      _web_error_response(Some(webappname), HStatus.NotFound, "Static Form operation-result operation not found", req.uri.path.renderString)
    else if (!_is_web_authorized(app, service, operation, Some(req)))
      _forbidden_web(req, Some(webappname), Some(service), Some(operation))
    else {
      val started = System.nanoTime()
      val queryvalues = _query_values(req)
      val values = widget.values ++ queryvalues
      val form = Record.create(values.toVector)
      val query = _query_record(req)
      val header = _web_operation_result_header(req, query, form, widget.label.getOrElse(s"${service}.${operation}"))
      _operation_dispatch_form(app, service, operation, form) match {
        case Consequence.Success(dispatchform) =>
          val result = _dispatch_operation_result(
            app,
            service,
            operation,
            HttpRequest.fromPath(
              method = HttpRequest.POST,
              path = s"/${app}/${service}/${operation}",
              query = query,
              header = header,
              form = dispatchform
            )
          )
          val res = result.response
          val continuation = _create_form_continuation(app, service, operation, form, res, _form_chunk_size(form))
          val resultvalues = values ++ _continuation_values(continuation)
          val properties = _form_result_properties(
            app,
            service,
            operation,
            result,
            resultvalues,
            _form_page_view_context_values(req, app, service, operation, resultvalues)
          )
          _prepared_form_result_template(app, service, operation, res.code, properties.page.values) match {
            case Consequence.Success(template) =>
              _html(_static_form_app_renderer.renderFormResult(properties, template), Some(webappname)).map { response =>
                RuntimeDashboardMetrics.recordHtmlRequest(
                  req.method.name,
                  req.uri.path.renderString,
                  res.code,
                  (System.nanoTime() - started) / 1000000L
                )
                response
              }
            case Consequence.Failure(conclusion) =>
              _web_error_response(Some(webappname), conclusion, req.uri.path.renderString, req.method.name)
          }
        case Consequence.Failure(conclusion) =>
          _web_error_response(Some(webappname), conclusion, req.uri.path.renderString, req.method.name)
      }
    }
  }

  private def _web_operation_result_header(
    req: org.http4s.Request[IO],
    query: Record,
    form: Record,
    label: String
  ): Record = {
    val base = _development_form_header_record(req, query, form)
    if (!_is_development_operation_mode(_operation_mode))
      base
    else {
      Record.create(
        _with_header_if_absent(
          _with_header_if_absent(
            _with_header_if_absent(base.asMap.toVector, "x-textus-debug-request-kind", "page-render"),
            "x-textus-debug-label",
            label
          ),
          "x-textus-debug-display",
          "always"
        )
      )
    }
  }

  private[http] def _component_web_app_or_not_found(
    first: String,
    second: String,
    req: Option[org.http4s.Request[IO]] = None
  ): IO[HResponse[IO]] =
    if (_is_component_entry_page(second))
      _component_web_entry_or_not_found(first, req)
    else _component_web_app_route(first, Vector("web", first, second)) match {
      case Some(route) =>
        _component_web_app(route.target.component, route.target.normalizedApp, route.remainingPath, req)
      case None =>
        engine.webDescriptor.webRouteFor(Vector("web", first, second)) match {
          case Some(route) =>
            _component_web_app(route.target.component, route.target.normalizedApp, route.remainingPath, req)
          case None =>
            _web_error_response(
              Some(first),
              HStatus.NotFound,
              "Web app route not found",
              req.map(_.uri.path.renderString).getOrElse(s"/web/$first/$second")
            )
        }
    }

  private def _component_web_entry_or_not_found(
    componentname: String,
    req: Option[org.http4s.Request[IO]] = None
  ): IO[HResponse[IO]] =
    _component_web_entry_app(componentname) match {
      case Right(Some(app)) =>
        _component_web_app(componentname, app.normalizedName, Vector.empty, req)
      case Right(None) =>
        _web_error_response(
          Some(componentname),
          HStatus.NotFound,
          "Web app route not found",
          req.map(_.uri.path.renderString).getOrElse(s"/web/${componentname}")
        )
      case Left(message) =>
        _web_error_response(
          Some(componentname),
          HStatus.InternalServerError,
          message,
          req.map(_.uri.path.renderString).getOrElse(s"/web/${componentname}")
        )
    }

  private def _component_web_entry_app(
    componentname: String
  ): Either[String, Option[WebDescriptor.App]] =
    if (!_component_exists(componentname))
      Right(None)
    else {
      val candidates = engine.webDescriptor.componentEntryApps.filter { app =>
        app.effectiveKind.equalsIgnoreCase("static-form") &&
          _web_app_static_html_content(Some(componentname), app.normalizedName, Vector.empty).nonEmpty
      }
      candidates match {
        case Vector() => Right(None)
        case Vector(app) => Right(Some(app))
        case xs =>
          Left(s"Multiple component Web entry apps configured for ${componentname}: ${xs.map(_.normalizedName).mkString(", ")}")
      }
    }

  private def _is_component_entry_page(
    page: String
  ): Boolean =
    page == "index" || page == "index.html"

  private def _component_admin(app: String): IO[HResponse[IO]] =
    _static_form_app_renderer.renderComponentAdmin(engine.runtimeSubsystem, app, engine.webDescriptor) match {
      case Some(p) => _html(p)
      case None =>
        IO.pure(HResponse[IO](HStatus.NotFound).withEntity("Component admin not found"))
    }

  private def _component_admin_descriptor(app: String): IO[HResponse[IO]] =
    _static_form_app_renderer.renderComponentAdminDescriptor(engine.runtimeSubsystem, app, engine.webDescriptor) match {
      case Some(p) => _html(p)
      case None =>
        IO.pure(HResponse[IO](HStatus.NotFound).withEntity("Component descriptor admin not found"))
    }

  private def _component_admin_page(
    app: String,
    entry: WebDescriptor.AdminPage
  ): IO[HResponse[IO]] =
    _component_web_app(app, "admin", Vector(entry.normalizedName))

  private def _component_admin_entities(app: String): IO[HResponse[IO]] =
    _static_form_app_renderer.renderComponentAdminEntities(engine.runtimeSubsystem, app) match {
      case Some(p) => _html(p)
      case None =>
        IO.pure(HResponse[IO](HStatus.NotFound).withEntity("Component entity admin not found"))
    }

  private def _component_admin_entity_type(req: HRequest[IO], app: String, entity: String): IO[HResponse[IO]] =
    _static_form_app_renderer.renderComponentAdminEntityType(engine.runtimeSubsystem, app, entity, _page_request(req), engine.webDescriptor, _query_values(req)) match {
      case Some(p) => _html(p)
      case None =>
        IO.pure(HResponse[IO](HStatus.NotFound).withEntity("Component entity type admin not found"))
    }

  private def _component_admin_entity_detail(req: HRequest[IO], app: String, entity: String, id: String): IO[HResponse[IO]] =
    _static_form_app_renderer.renderComponentAdminEntityDetail(engine.runtimeSubsystem, app, entity, id, engine.webDescriptor, _query_values(req)) match {
      case Some(p) => _html(p)
      case None =>
        IO.pure(HResponse[IO](HStatus.NotFound).withEntity("Component entity detail admin not found"))
    }

  private def _component_admin_entity_edit(req: HRequest[IO], app: String, entity: String, id: String): IO[HResponse[IO]] =
    _static_form_app_renderer.renderComponentAdminEntityEdit(engine.runtimeSubsystem, app, entity, id, values = _query_values(req), webDescriptor = engine.webDescriptor) match {
      case Some(p) => _html(p)
      case None =>
        IO.pure(HResponse[IO](HStatus.NotFound).withEntity("Component entity edit admin not found"))
    }

  private def _component_admin_entity_new(app: String, entity: String): IO[HResponse[IO]] =
    _static_form_app_renderer.renderComponentAdminEntityNew(engine.runtimeSubsystem, app, entity, webDescriptor = engine.webDescriptor) match {
      case Some(p) => _html(p)
      case None =>
        IO.pure(HResponse[IO](HStatus.NotFound).withEntity("Component entity new admin not found"))
    }

  private def _component_admin_data(app: String): IO[HResponse[IO]] =
    _static_form_app_renderer.renderComponentAdminData(engine.runtimeSubsystem, app) match {
      case Some(p) => _html(p)
      case None =>
        IO.pure(HResponse[IO](HStatus.NotFound).withEntity("Component data admin not found"))
    }

  private def _component_admin_data_type(req: HRequest[IO], app: String, data: String): IO[HResponse[IO]] =
    _static_form_app_renderer.renderComponentAdminDataType(engine.runtimeSubsystem, app, data, _page_request(req), engine.webDescriptor) match {
      case Some(p) => _html(p)
      case None =>
        IO.pure(HResponse[IO](HStatus.NotFound).withEntity("Component data type admin not found"))
    }

  private def _component_admin_data_detail(app: String, data: String, id: String): IO[HResponse[IO]] =
    _static_form_app_renderer.renderComponentAdminDataDetail(engine.runtimeSubsystem, app, data, id, engine.webDescriptor) match {
      case Some(p) => _html(p)
      case None =>
        IO.pure(HResponse[IO](HStatus.NotFound).withEntity("Component data detail admin not found"))
    }

  private def _component_admin_data_edit(app: String, data: String, id: String): IO[HResponse[IO]] =
    _static_form_app_renderer.renderComponentAdminDataEdit(engine.runtimeSubsystem, app, data, id, webDescriptor = engine.webDescriptor) match {
      case Some(p) => _html(p)
      case None =>
        IO.pure(HResponse[IO](HStatus.NotFound).withEntity("Component data edit admin not found"))
    }

  private def _component_admin_data_new(app: String, data: String): IO[HResponse[IO]] =
    _static_form_app_renderer.renderComponentAdminDataNew(engine.runtimeSubsystem, app, data, webDescriptor = engine.webDescriptor) match {
      case Some(p) => _html(p)
      case None =>
        IO.pure(HResponse[IO](HStatus.NotFound).withEntity("Component data new admin not found"))
    }

  private def _component_admin_views(app: String): IO[HResponse[IO]] =
    _static_form_app_renderer.renderComponentAdminViews(engine.runtimeSubsystem, app) match {
      case Some(p) => _html(p)
      case None =>
        IO.pure(HResponse[IO](HStatus.NotFound).withEntity("Component view admin not found"))
    }

  private def _component_admin_view_detail(req: HRequest[IO], app: String, view: String): IO[HResponse[IO]] =
    _static_form_app_renderer.renderComponentAdminViewDetail(engine.runtimeSubsystem, app, view, _page_request(req), engine.webDescriptor) match {
      case Some(p) => _html(p)
      case None =>
        IO.pure(HResponse[IO](HStatus.NotFound).withEntity("Component view detail admin not found"))
    }

  private def _component_admin_view_instance_detail(app: String, view: String, id: String): IO[HResponse[IO]] =
    _static_form_app_renderer.renderComponentAdminViewInstanceDetail(engine.runtimeSubsystem, app, view, id, engine.webDescriptor) match {
      case Some(p) => _html(p)
      case None =>
        IO.pure(HResponse[IO](HStatus.NotFound).withEntity("Component view instance detail admin not found"))
    }

  private def _component_admin_aggregates(app: String): IO[HResponse[IO]] =
    _static_form_app_renderer.renderComponentAdminAggregates(engine.runtimeSubsystem, app) match {
      case Some(p) => _html(p)
      case None =>
        IO.pure(HResponse[IO](HStatus.NotFound).withEntity("Component aggregate admin not found"))
    }

  private def _component_admin_aggregate_detail(req: HRequest[IO], app: String, aggregate: String): IO[HResponse[IO]] =
    _static_form_app_renderer.renderComponentAdminAggregateDetail(engine.runtimeSubsystem, app, aggregate, _page_request(req), engine.webDescriptor) match {
      case Some(p) => _html(p)
      case None =>
        IO.pure(HResponse[IO](HStatus.NotFound).withEntity("Component aggregate detail admin not found"))
    }

  private def _component_admin_aggregate_instance_detail(app: String, aggregate: String, id: String): IO[HResponse[IO]] =
    _static_form_app_renderer.renderComponentAdminAggregateInstanceDetail(engine.runtimeSubsystem, app, aggregate, id, engine.webDescriptor) match {
      case Some(p) => _html(p)
      case None =>
        IO.pure(HResponse[IO](HStatus.NotFound).withEntity("Component aggregate instance detail admin not found"))
    }

  private[http] def _static_form_app(
    app: String,
    page: Vector[String]
  ): IO[HResponse[IO]] =
    _static_form_app(None, app, page)

  private[http] def _static_form_app(
    req: Option[org.http4s.Request[IO]],
    app: String,
    page: Vector[String]
  ): IO[HResponse[IO]] =
    _static_form_app_renderer.render(engine.runtimeSubsystem, app, page, engine.webDescriptor) match {
      case Some(p) => _html(req, p, Some(app))
      case None =>
        _web_error_response(
          Some(app),
          HStatus.NotFound,
          "Static Form App not found",
          s"/web/${app}${page.map(p => s"/${p}").mkString}"
        )
    }

  private def _form_index(app: String): IO[HResponse[IO]] =
    _static_form_app_renderer.renderFormIndex(engine.runtimeSubsystem, app, engine.webDescriptor) match {
      case Some(p) =>
        _html(p, Some(app))
      case None =>
        IO.pure(HResponse[IO](HStatus.NotFound).withEntity("Form App not found"))
    }

  private def _operation_form(
    req: org.http4s.Request[IO],
    app: String,
    service: String,
    operation: String
  ): IO[HResponse[IO]] =
    if (!_is_web_authorized(app, service, operation, Some(req)))
      _forbidden_web(req, Some(app), Some(service), Some(operation))
    else {
      val csrf = _web_csrf_context(req)
      val values = _query_values(req) + ("csrf" -> csrf.token)
      _static_form_app_renderer.renderOperationForm(engine.runtimeSubsystem, app, service, operation, engine.webDescriptor, values) match {
      case Some(p) =>
        _html(Some(req), _with_csrf_cookie(p, csrf), Some(app))
      case None =>
        IO.pure(HResponse[IO](HStatus.NotFound).withEntity("Operation form not found"))
      }
    }

  private[http] def _operation_form_api_definition(
    req: org.http4s.Request[IO],
    app: String,
    service: String,
    operation: String
  ): IO[HResponse[IO]] =
    if (!_is_form_enabled(app, service, operation)) {
      _not_found_api_response(req, "Operation form API not found", Some(app), Some(service), Some(operation))
    } else if (!_is_web_authorized(app, service, operation, Some(req))) {
      _forbidden_api(req, Some(app), Some(service), Some(operation))
    } else {
      _static_form_app_renderer.renderOperationFormDefinition(engine.runtimeSubsystem, app, service, operation, engine.webDescriptor) match {
        case Some(p) =>
          _json(p)
        case None =>
          _not_found_api_response(req, "Operation form API not found", Some(app), Some(service), Some(operation))
      }
    }

  private[http] def _component_admin_entity_form_api_definition(
    req: org.http4s.Request[IO],
    app: String,
    entity: String
  ): IO[HResponse[IO]] =
    if (!_is_web_authorized(app, "admin.entities", entity, Some(req))) {
      _forbidden_api(req, Some(app), Some("admin.entities"), Some(entity))
    } else {
      _static_form_app_renderer.renderComponentAdminEntityFormDefinition(engine.runtimeSubsystem, app, entity, engine.webDescriptor) match {
        case Some(p) =>
          _json(p)
        case None =>
          _not_found_api_response(req, "Component entity form API not found", Some(app), Some("admin.entities"), Some(entity))
      }
    }

  private[http] def _component_admin_entity_update_form_api_definition(
    req: org.http4s.Request[IO],
    app: String,
    entity: String,
    id: String
  ): IO[HResponse[IO]] =
    if (!_is_web_authorized(app, "admin.entities", entity, Some(req))) {
      _forbidden_api(req, Some(app), Some("admin.entities"), Some(entity))
    } else {
      _static_form_app_renderer.renderComponentAdminEntityUpdateFormDefinition(engine.runtimeSubsystem, app, entity, id, engine.webDescriptor) match {
        case Some(p) =>
          _json(p)
        case None =>
          _not_found_api_response(req, "Component entity update form API not found", Some(app), Some("admin.entities"), Some(entity))
      }
    }

  private[http] def _component_admin_data_form_api_definition(
    req: org.http4s.Request[IO],
    app: String,
    data: String
  ): IO[HResponse[IO]] =
    if (!_is_web_authorized(app, "admin.data", data, Some(req))) {
      _forbidden_api(req, Some(app), Some("admin.data"), Some(data))
    } else {
      _static_form_app_renderer.renderComponentAdminDataFormDefinition(engine.runtimeSubsystem, app, data, engine.webDescriptor) match {
        case Some(p) =>
          _json(p)
        case None =>
          _not_found_api_response(req, "Component data form API not found", Some(app), Some("admin.data"), Some(data))
      }
    }

  private[http] def _component_admin_data_update_form_api_definition(
    req: org.http4s.Request[IO],
    app: String,
    data: String,
    id: String
  ): IO[HResponse[IO]] =
    if (!_is_web_authorized(app, "admin.data", data, Some(req))) {
      _forbidden_api(req, Some(app), Some("admin.data"), Some(data))
    } else {
      _static_form_app_renderer.renderComponentAdminDataUpdateFormDefinition(engine.runtimeSubsystem, app, data, id, engine.webDescriptor) match {
        case Some(p) =>
          _json(p)
        case None =>
          _not_found_api_response(req, "Component data update form API not found", Some(app), Some("admin.data"), Some(data))
      }
    }

  private[http] def _component_admin_view_form_api_definition(
    req: org.http4s.Request[IO],
    app: String,
    view: String
  ): IO[HResponse[IO]] =
    if (!_is_web_authorized(app, "admin.views", view, Some(req))) {
      _forbidden_api(req, Some(app), Some("admin.views"), Some(view))
    } else {
      _static_form_app_renderer.renderComponentAdminViewFormDefinition(engine.runtimeSubsystem, app, view, engine.webDescriptor) match {
        case Some(p) =>
          _json(p)
        case None =>
          _not_found_api_response(req, "Component view form API not found", Some(app), Some("admin.views"), Some(view))
      }
    }

  private[http] def _component_admin_aggregate_form_api_definition(
    req: org.http4s.Request[IO],
    app: String,
    aggregate: String
  ): IO[HResponse[IO]] =
    if (!_is_web_authorized(app, "admin.aggregates", aggregate, Some(req))) {
      _forbidden_api(req, Some(app), Some("admin.aggregates"), Some(aggregate))
    } else {
      _static_form_app_renderer.renderComponentAdminAggregateFormDefinition(engine.runtimeSubsystem, app, aggregate, engine.webDescriptor) match {
        case Some(p) =>
          _json(p)
        case None =>
          _not_found_api_response(req, "Component aggregate form API not found", Some(app), Some("admin.aggregates"), Some(aggregate))
      }
    }

  private[http] def _submit_operation_form(
    req: org.http4s.Request[IO],
    app: String,
    service: String,
    operation: String
  ): IO[HResponse[IO]] = {
    val generated =
      if (!_is_form_enabled(app, service, operation)) {
        IO.pure(HResponse[IO](HStatus.NotFound).withEntity("Operation form not found"))
      } else if (!_is_web_authorized(app, service, operation, Some(req))) {
        _forbidden_web(req, Some(app), Some(service), Some(operation))
      } else {
        val started = System.nanoTime()
        for {
          form <- _to_form_record(req)
          pagevalues = _form_values(form)
          response <-
            if (!_verify_operation_form_csrf(req, form))
              _csrf_forbidden_response(req, app, started)
            else _operation_form_values(app, service, operation, form) match {
              case Consequence.Success(operationvalues) =>
                val validation = _static_form_app_renderer.validateOperationForm(
                  engine.runtimeSubsystem,
                  app,
                  service,
                  operation,
                  operationvalues,
                  engine.webDescriptor
                )
                validation match {
                  case Some(result) if !result.valid =>
                    val page = _static_form_app_renderer.renderOperationForm(
                      engine.runtimeSubsystem,
                      app,
                      service,
                      operation,
                      engine.webDescriptor,
                      _with_form_debug_panel_flag(pagevalues),
                      Some(result),
                      _operation_mode,
                      showExecutionDebugPanel = true
                    ).getOrElse(_static_form_app_renderer.renderFormResult(
                      _form_result_properties(app, service, operation, HttpResponse.Text(
                        HttpStatus.BadRequest,
                        ContentType(MimeType("text/plain"), Some(StandardCharsets.UTF_8)),
                        Bag.text("Validation failed.", StandardCharsets.UTF_8)
                      ), pagevalues, _form_page_view_context_values(req, app, service, operation, pagevalues))
                    ))
                    _html_status(page, HStatus.BadRequest, Some(app)).map { html =>
                      RuntimeDashboardMetrics.recordHtmlRequest(
                        req.method.name,
                        req.uri.path.renderString,
                        HStatus.BadRequest.code,
                        (System.nanoTime() - started) / 1000000L
                      )
                      html
                    }
                  case _ =>
                    _submit_valid_operation_form(req, app, service, operation, form, pagevalues, started)
                }
              case Consequence.Failure(conclusion) =>
                _web_error_response(Some(app), conclusion, req.uri.path.renderString, req.method.name)
            }
        } yield response
      }
    if (_is_job_experience_command(app, service, operation)) _job_experience_private(generated)
    else generated
  }

  private def _submit_valid_operation_form(
    req: org.http4s.Request[IO],
    app: String,
    service: String,
    operation: String,
    form: Record,
    values: Map[String, String],
    started: Long
  ): IO[HResponse[IO]] = {
    val query = _query_record(req)
    _stage_job_input_form(app, service, operation, form) match {
      case Consequence.Success(dispatchform0) =>
        _operation_dispatch_form(app, service, operation, dispatchform0) match {
          case Consequence.Success(dispatchform) =>
            val result = _dispatch_operation_result(
              app,
              service,
              operation,
              HttpRequest.fromPath(
                method = HttpRequest.POST,
                path = s"/${app}/${service}/${operation}",
                query = query,
                header = _development_form_header_record(req, query, dispatchform0),
                form = dispatchform
              )
            )
            _annotate_application_job(result, app, service, operation)
            val res = result.response
            val continuation = _create_form_continuation(app, service, operation, dispatchform0, res, _form_chunk_size(dispatchform0))
            val resultvalues = values ++ _continuation_values(continuation)
            val properties = _form_result_properties(
              app,
              service,
              operation,
              result,
              resultvalues,
              _form_page_view_context_values(req, app, service, operation, resultvalues)
            )
            _form_transition_response(app, service, operation, dispatchform0, res, properties).map { response =>
              RuntimeDashboardMetrics.recordHtmlRequest(
                req.method.name,
                req.uri.path.renderString,
                res.code,
                (System.nanoTime() - started) / 1000000L
              )
              response
            }
          case Consequence.Failure(conclusion) =>
            _web_error_response(Some(app), conclusion, req.uri.path.renderString, req.method.name)
        }
      case Consequence.Failure(conclusion) =>
        _web_error_response(Some(app), conclusion, req.uri.path.renderString, req.method.name)
    }
  }

  private final case class JobInputSource(
    fieldname: String,
    bytes: Array[Byte],
    filename: Option[String],
    contenttype: ContentType
  )

  private def _stage_job_input_form(
    app: String,
    service: String,
    operation: String,
    form: Record
  ): Consequence[Record] =
    if (!_should_stage_job_input_form(app, service, operation, form))
      Consequence.success(form)
    else
      _job_input_source(form) match {
        case None => Consequence.success(form)
        case Some(source) =>
          val now = Instant.now()
          val common = Vector(
            "cncf.job.input.fieldName" -> source.fieldname,
            "cncf.job.input.filename" -> source.filename.getOrElse(""),
            "cncf.job.input.contentType" -> source.contenttype.header,
            "cncf.job.input.byteSize" -> source.bytes.length.toString,
            "cncf.job.input.sha256" -> _sha256(source.bytes),
            "cncf.job.input.retention" -> _job_input_retention_policy().print,
            "cncf.job.input.ttlSeconds" -> _job_input_retention_ttl_seconds().toString,
            "cncf.job.input.createdAt" -> now.toString
          )
          val payload =
            if (source.bytes.length.toLong <= _job_input_inline_threshold_bytes())
              Consequence.success(common ++ Vector(
                "cncf.job.input.storage" -> "inline",
                "cncf.job.input.inlineBase64" -> java.util.Base64.getEncoder.encodeToString(source.bytes)
              ))
            else
              _stage_job_input_blob(app, source, now).map { blobid =>
                common ++ Vector(
                  "cncf.job.input.storage" -> "blob",
                  "cncf.job.input.blobId" -> blobid
                )
              }
          payload.map { fields =>
            val removed = Set(source.fieldname, "file", "fileContent")
            val kept = form.fields.filterNot(f => removed.contains(f.key)).map(f => f.key -> f.value.single)
            Record.create(kept ++ fields)
          }
      }

  private def _should_stage_job_input_form(
    app: String,
    service: String,
    operation: String,
    form: Record
  ): Boolean =
    _job_input_source(form).isDefined

  private def _is_async_job_operation(
    app: String,
    service: String,
    operation: String
  ): Boolean =
    _operation_definition_for_route(app, service, operation)
      .exists(_.effectiveCommandExecutionPolicy.managedByJob)

  private def _operation_definition_for_route(
    app: String,
    service: String,
    operation: String
  ): Option[org.goldenport.cncf.operation.CmlOperationDefinition] = {
    val canonicaloperation = RecordKeyNaming.toCanonicalCamelName(operation)
    _component(app).flatMap { component =>
      _protocol_operation_definition_for_route(component, service, operation).flatMap { op =>
        component.operationDefinitions.find(d =>
          NamingConventions.equivalentByNormalized(d.name, operation) ||
            NamingConventions.equivalentByNormalized(d.name, canonicaloperation) ||
            NamingConventions.equivalentByNormalized(d.name, op.name)
        )
      }
    }
  }

  private def _protocol_operation_definition_for_route(
    component: org.goldenport.cncf.component.Component,
    service: String,
    operation: String
  ): Option[OperationDefinition] = {
    val canonicaloperation = RecordKeyNaming.toCanonicalCamelName(operation)
    component.protocol.services.services.find(s => NamingConventions.equivalentByNormalized(s.name, service))
      .flatMap { servicedef =>
        servicedef.operations.operations.find(d =>
          NamingConventions.equivalentByNormalized(d.name, operation) ||
            NamingConventions.equivalentByNormalized(d.name, canonicaloperation)
        )
      }
  }

  private def _job_input_source(form: Record): Option[JobInputSource] =
    form.asMap.get("file") match {
      case Some(MimeBody(contenttype, bag)) =>
        Some(JobInputSource(
          "file",
          Using.resource(bag.openInputStream())(_.readAllBytes()),
          form.getString("file.filename").filter(_.nonEmpty),
          contenttype
        ))
      case _ =>
        _form_field_text(form, "fileContent").filter(_.nonEmpty).map { text =>
          JobInputSource(
            "fileContent",
            text.getBytes(StandardCharsets.UTF_8),
            form.getString("fileName").filter(_.nonEmpty),
            ContentType.TEXT_PLAIN
          )
        }
    }

  private def _form_field_text(
    form: Record,
    key: String
  ): Option[String] =
    form.getString(key).orElse(form.asMap.get(key).map(_.toString))

  private def _stage_job_input_blob(
    app: String,
    source: JobInputSource,
    now: Instant
  ): Consequence[String] =
    _component(app) match {
      case Some(component) =>
        given ExecutionContext = ExecutionContext.create()
        val id = summon[ExecutionContext].idGeneration.entityId(BlobRepository.CollectionId)
        BlobPayloadSupport.putManagedPayload(
          component,
          id,
          BlobKind.Attachment,
          source.filename,
          source.contenttype,
          Bag.binary(source.bytes),
          Map(
            "cncf.job.input" -> "true",
            "cncf.job.input.createdAt" -> now.toString,
            "cncf.job.input.fieldName" -> source.fieldname
          )
        ).map(_.id.value)
      case None =>
        Consequence.operationNotFound(s"component:$app")
    }

  private def _job_input_inline_threshold_bytes(): Long =
    _config_long("cncf.job.input.inline-threshold-bytes")
      .orElse(_config_long("textus.job.input.inline-threshold-bytes"))
      .getOrElse(JobInput.DefaultInlineThresholdBytes)

  private def _job_input_retention_policy(): JobInputRetentionPolicy =
    _config_string("cncf.job.input.retention")
      .flatMap(JobInputRetentionPolicy.parse)
      .getOrElse(JobInputRetentionPolicy.Ttl)

  private def _job_input_retention_ttl_seconds(): Long =
    _config_long("cncf.job.input.ttl-seconds")
      .orElse(_config_long("textus.job.input.ttl-seconds"))
      .getOrElse(JobInput.DefaultTtl.getSeconds)

  private def _config_string(key: String): Option[String] =
    RuntimeConfig.getString(engine.runtimeSubsystem.configuration, key)

  private def _config_long(key: String): Option[Long] =
    _config_string(key).flatMap(x => scala.util.Try(x.trim.toLong).toOption)

  private def _sha256(bytes: Array[Byte]): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).map("%02x".format(_)).mkString

  private[http] def _submit_operation_form_api(
    req: org.http4s.Request[IO],
    app: String,
    service: String,
    operation: String
  ): IO[HResponse[IO]] =
    if (!_is_form_enabled(app, service, operation)) {
      _not_found_api_response(req, "Operation form API not found", Some(app), Some(service), Some(operation))
    } else if (!_is_web_authorized(app, service, operation, Some(req))) {
      _forbidden_api(req, Some(app), Some(service), Some(operation))
    } else {
      val started = System.nanoTime()
      for {
        form <- _to_form_record(req)
        query = _query_record(req)
        header = _development_form_header_record(req, query, form)
        out <- _operation_dispatch_form(app, service, operation, form) match {
          case Consequence.Success(dispatchform) =>
            val componentsegment = _dispatch_component_segment(app)
            val result = _dispatch_operation_execution(
              componentsegment,
              service,
              operation,
              HttpRequest.fromPath(
                method = HttpRequest.POST,
                path = s"/${componentsegment}/${service}/${operation}",
                query = query,
                header = header,
                form = dispatchform
              )
            )
            val res = result.response
            _to_http_execution_response(
              result,
              Some(req),
              component = Some(app),
              service = Some(service),
              operation = Some(operation)
            ).map { response =>
              RuntimeDashboardMetrics.recordHtmlRequest(
                req.method.name,
                req.uri.path.renderString,
                res.code,
                (System.nanoTime() - started) / 1000000L
              )
              response
            }
          case Consequence.Failure(conclusion) =>
            _operation_conclusion_api_response(req, conclusion, Some(app), Some(service), Some(operation))
        }
      } yield out
    }

  private[http] def _validate_operation_form_api(
    req: org.http4s.Request[IO],
    app: String,
    service: String,
    operation: String
  ): IO[HResponse[IO]] =
    if (!_is_form_enabled(app, service, operation)) {
      _not_found_api_response(req, "Operation form validation API not found", Some(app), Some(service), Some(operation))
    } else if (!_is_web_authorized(app, service, operation, Some(req))) {
      _forbidden_api(req, Some(app), Some(service), Some(operation))
    } else {
      for {
        form <- _to_plain_form_record(req)
        response <- _operation_form_values(app, service, operation, form) match {
          case Consequence.Success(operationvalues) =>
            _static_form_app_renderer.renderOperationFormValidation(
              engine.runtimeSubsystem,
              app,
              service,
              operation,
              operationvalues,
              engine.webDescriptor
            ) match {
              case Some(p) => _json(p)
              case None => _not_found_api_response(req, "Operation form validation API not found", Some(app), Some(service), Some(operation))
            }
          case Consequence.Failure(conclusion) =>
            _operation_conclusion_api_response(req, conclusion, Some(app), Some(service), Some(operation))
        }
      } yield response
    }

  private[http] def _operation_form_continue(
    req: org.http4s.Request[IO],
    app: String,
    service: String,
    operation: String,
    id: String
  ): IO[HResponse[IO]] =
    if (!_is_form_enabled(app, service, operation))
      IO.pure(HResponse[IO](HStatus.NotFound).withEntity("Form continuation not found"))
    else if (!_is_web_authorized(app, service, operation, Some(req)))
      _forbidden_web(req, Some(app), Some(service), Some(operation))
    else
    _form_continuations.get(id) match {
      case Some(continuation) if continuation.matches(app, service, operation) =>
        val started = System.nanoTime()
        val queryvalues = _query_values(req)
        val pagingvalues = queryvalues.filter { case (k, _) => k == "page" || k == "pageSize" || k == "includeTotal" }
        val res = continuation.response
        val continuationvalues =
          if (_boolean_param(queryvalues, "includeTotal"))
            _continuation_values(continuation) + (
              "paging.href" -> s"/form/${continuation.app}/${continuation.service}/${continuation.operation}/continue/${continuation.id}?page={page}&pageSize={pageSize}&includeTotal=true"
            )
          else
            _continuation_values(continuation)
        val pagevalues = _form_result_page_values(continuation.form)
        val values = continuationvalues ++ pagevalues ++ pagingvalues.map { case (k, v) => s"paging.${k}" -> v }
        _prepared_form_result_template(app, service, operation, res.code, values) match {
          case Consequence.Success(template) =>
            val page = _static_form_app_renderer.renderFormResult(
              _form_result_properties(
                app,
                service,
                operation,
                res,
                values,
                _form_page_view_context_values(req, app, service, operation, values)
              ),
              template
            )
            _html(page, Some(app)).map { html =>
              RuntimeDashboardMetrics.recordHtmlRequest(
                req.method.name,
                req.uri.path.renderString,
                res.code,
                (System.nanoTime() - started) / 1000000L
              )
              html
            }
          case Consequence.Failure(conclusion) =>
            _web_error_response(Some(app), conclusion, req.uri.path.renderString, req.method.name)
        }
      case _ =>
        IO.pure(HResponse[IO](HStatus.NotFound).withEntity("Form continuation not found"))
    }

  private[http] def _dispatch_operation(
    app: String,
    service: String,
    operation: String,
    request: HttpRequest
  ): HttpResponse =
    _dispatch_operation_result(app, service, operation, request).response

  private[http] def _dispatch_operation_result(
    app: String,
    service: String,
    operation: String,
    request: HttpRequest
  ): HttpExecutionResult =
    _dispatch_operation_execution(app, service, operation, request).toLegacy

  private[http] def _dispatch_operation_execution(
    app: String,
    service: String,
    operation: String,
    request: HttpRequest
  ): HttpExecutionEnvelope = {
    given ExecutionContext = ExecutionContext.create()
    val context = DslChokepointContext(
      domain = "web",
      operation = "operation.dispatch",
      componentName = Some(app),
      resourceName = Some(s"${service}.${operation}"),
      commandName = Some(operation),
      attributes = Record.dataAuto(
        "web.service" -> service,
        "web.operation" -> operation,
        "web.dispatch.target" -> _operation_dispatcher.targetName
      )
    )
    DslChokepointRunner.run(context) {
      DslChokepointRunner.phase(context, DslChokepointPhase.Method) {
        org.goldenport.Consequence.success(
          _operation_dispatcher.dispatchWithExecutionResponse(
            _canonicalize_presentation_component_request(request)
          )
        )
      }
    } match {
      case org.goldenport.Consequence.Success(response) =>
        response
      case org.goldenport.Consequence.Failure(conclusion) =>
        val error = StructuredHttpError.fromConclusion(
          conclusion,
          request.path.asString,
          request.method.name,
          _operation_mode,
          component = Some(app),
          service = Some(service),
          operation = Some(operation)
        )
        HttpExecutionEnvelope(
            HttpResponse.Text(
            HttpStatus.fromInt(error.status).getOrElse(HttpStatus.InternalServerError),
            ContentType(MimeType("application/json"), Some(StandardCharsets.UTF_8)),
            Bag.text(error.envelopeJson, StandardCharsets.UTF_8)
          ),
          RuntimeContext.ExecutionMetadata.empty,
          None
        )
    }
  }

  private def _operation_dispatch_form(
    app: String,
    service: String,
    operation: String,
    form: Record
  ): Consequence[Record] = {
    val admincontext = Vector(
      "textus.admin.principalId" -> "principalId",
      "textus.admin.subjectId" -> "subjectId",
      "textus.admin.privilege" -> "cncf.security.privilege"
    ).flatMap { case (source, target) =>
      form.getString(source).filter(_.nonEmpty).map(target -> _)
    }
    val frameworkcontext = _framework_passthrough_form_values(form)
    val operationinput = _strip_framework_form_record(form)
    WebFormValueDecoder.decode(
      engine.webDescriptor,
      app,
      service,
      operation,
      operationinput
    ).map(_strip_blank_update_form_values(app, operation, _)).flatMap(_normalize_boundary_record(app, service, operation, _)).map { operationform =>
      Record(operationform.fields ++ Record.create(admincontext ++ frameworkcontext).fields)
    }
  }

  private def _operation_dispatch_record(
    app: String,
    service: String,
    operation: String,
    record: Record
  ): Consequence[Record] =
    _normalize_boundary_record(app, service, operation, _strip_framework_form_record(record))

  private[http] def _submit_component_admin_entity_update(
    req: org.http4s.Request[IO],
    app: String,
    entity: String,
    id: String
  ): IO[HResponse[IO]] = {
    if (!_is_web_authorized(app, "admin.entities", entity, Some(req), Some("admin.entity.update")))
      return _forbidden_web(req, Some(app), Some("admin.entities"), Some(entity))
    val started = System.nanoTime()
    for {
      form <- _to_form_record(req)
      validationrecord = form.upsertSingle("id", id)
      values = _form_values(validationrecord)
      validation = _static_form_app_renderer.validateComponentAdminEntityForm(engine.runtimeSubsystem, app, entity, values, engine.webDescriptor, Some("detail"))
      html <- validation match {
        case Some(result) if !result.valid =>
          _admin_entity_validation_error_response(app, entity, Some(id), values, result)
        case _ =>
          _component_entity_route_canonical_id(app, entity, id) match {
            case Some(canonicalid) =>
              val record = form.upsertSingle("id", canonicalid)
              val result = _dispatch_component_admin_entity_record("update", app, entity, record)
              val page = _static_form_app_renderer.renderComponentAdminEntityUpdateResult(app, entity, id, values, result.applied, result.message, result.response.code)
              _admin_form_transition_response(app, "entities", entity, "update", record, result, page)
            case None =>
              _web_error_response(Some(app), HStatus.BadRequest, s"Unknown entity route id: ${id}", req.uri.path.renderString)
          }
      }
    } yield {
      RuntimeDashboardMetrics.recordHtmlRequest(
        req.method.name,
        req.uri.path.renderString,
        html.status.code,
        (System.nanoTime() - started) / 1000000L
      )
      html
    }
  }

  private[http] def _submit_component_admin_entity_create(
    req: org.http4s.Request[IO],
    app: String,
    entity: String
  ): IO[HResponse[IO]] = {
    if (!_is_web_authorized(app, "admin.entities", entity, Some(req), Some("admin.entity.create")))
      return _forbidden_web(req, Some(app), Some("admin.entities"), Some(entity))
    val started = System.nanoTime()
    for {
      form <- _to_form_record(req)
      values = _form_values(form)
      validation = _static_form_app_renderer.validateComponentAdminEntityForm(engine.runtimeSubsystem, app, entity, values, engine.webDescriptor, Some("create"))
      html <- validation match {
        case Some(result) if !result.valid =>
          _admin_entity_validation_error_response(app, entity, None, values, result)
        case _ =>
          val result = _dispatch_component_admin_entity_record("create", app, entity, form)
          val page = _static_form_app_renderer.renderComponentAdminEntityCreateResult(app, entity, values, result.applied, result.message, result.response.code)
          _admin_form_transition_response(app, "entities", entity, "create", form, result, page)
      }
    } yield {
      RuntimeDashboardMetrics.recordHtmlRequest(
        req.method.name,
        req.uri.path.renderString,
        html.status.code,
        (System.nanoTime() - started) / 1000000L
      )
      html
    }
  }

  private[http] def _submit_component_admin_data_update(
    req: org.http4s.Request[IO],
    app: String,
    data: String,
    id: String
  ): IO[HResponse[IO]] = {
    if (!_is_web_authorized(app, "admin.data", data, Some(req), Some("admin.data.update")))
      return _forbidden_web(req, Some(app), Some("admin.data"), Some(data))
    val started = System.nanoTime()
    for {
      form <- _to_plain_form_record(req)
      record = form.upsertSingle("id", id)
      values = _form_values(record)
      validation = _static_form_app_renderer.validateComponentAdminDataForm(engine.runtimeSubsystem, app, data, values, engine.webDescriptor)
      html <- validation match {
        case Some(result) if !result.valid =>
          _admin_data_validation_error_response(app, data, Some(id), values, result)
        case _ =>
          val result = _dispatch_component_admin_data_record("update", app, data, record)
          val page = _static_form_app_renderer.renderComponentAdminDataUpdateResult(app, data, id, values, result.applied, result.message, result.response.code)
          _admin_form_transition_response(app, "data", data, "update", record, result, page)
      }
    } yield {
      RuntimeDashboardMetrics.recordHtmlRequest(
        req.method.name,
        req.uri.path.renderString,
        html.status.code,
        (System.nanoTime() - started) / 1000000L
      )
      html
    }
  }

  private[http] def _submit_component_admin_data_create(
    req: org.http4s.Request[IO],
    app: String,
    data: String
  ): IO[HResponse[IO]] = {
    if (!_is_web_authorized(app, "admin.data", data, Some(req), Some("admin.data.create")))
      return _forbidden_web(req, Some(app), Some("admin.data"), Some(data))
    val started = System.nanoTime()
    for {
      form <- _to_plain_form_record(req)
      values = _form_values(form)
      validation = _static_form_app_renderer.validateComponentAdminDataForm(engine.runtimeSubsystem, app, data, values, engine.webDescriptor)
      html <- validation match {
        case Some(result) if !result.valid =>
          _admin_data_validation_error_response(app, data, None, values, result)
        case _ =>
          val result = _dispatch_component_admin_data_record("create", app, data, form)
          val page = _static_form_app_renderer.renderComponentAdminDataCreateResult(app, data, values, result.applied, result.message, result.response.code)
          _admin_form_transition_response(app, "data", data, "create", form, result, page)
      }
    } yield {
      RuntimeDashboardMetrics.recordHtmlRequest(
        req.method.name,
        req.uri.path.renderString,
        html.status.code,
        (System.nanoTime() - started) / 1000000L
      )
      html
    }
  }

  private def _dispatch_component_admin_data_record(
    operation: String,
    app: String,
    data: String,
    record: Record
  ): AdminFormDispatchResult = {
    val componentid = _presentation_component(app).map(_.componentId.name).getOrElse(app)
    val response = _dispatch_operation(
      "admin",
      "data",
      operation,
      HttpRequest.fromPath(
        method = HttpRequest.POST,
        path = s"/admin/data/${operation}",
        form = record
          .upsertSingle("component", componentid)
          .upsertSingle("data", data)
      )
    )
    AdminFormDispatchResult(response, "Data record was applied.")
  }

  private def _dispatch_component_admin_entity_record(
    operation: String,
    app: String,
    entity: String,
    record: Record
  ): AdminFormDispatchResult = {
    val componentid = _presentation_component(app).map(_.componentId.name).getOrElse(app)
    val response = _dispatch_operation(
      "admin",
      "entity",
      operation,
      HttpRequest.fromPath(
        method = HttpRequest.POST,
        path = s"/admin/entity/${operation}",
        form = record
          .upsertSingle("component", componentid)
          .upsertSingle("entity", entity),
        header = Record.data(
          EntityMutationAdapterDefaults.profilePropertyName ->
            EntityMutationAdapterDefaults.webFormProfile
        )
      )
    )
    AdminFormDispatchResult(response, "Entity record was applied.")
  }

  private final case class AdminFormDispatchResult(
    response: HttpResponse,
    defaultsuccessmessage: String
) {
    def applied: Boolean =
      response.code >= 200 && response.code < 300

    def message: String =
      response.getString.getOrElse {
        if (applied) defaultsuccessmessage else s"HTTP ${response.code}"
      }
  }

  private final case class WebRequestExecution(
    executioncontext: ExecutionContext,
    resolution: WebExecutionPolicyResolution
  )

  private def _admin_form_transition_response(
    app: String,
    surface: String,
    collection: String,
    operation: String,
    form: Record,
    result: AdminFormDispatchResult,
    fallback: StaticFormAppRenderer.Page
  ): IO[HResponse[IO]] = {
    val descriptor = _admin_form_descriptor(app, surface, collection, operation)
    val redirect =
      if (result.applied)
        descriptor.flatMap(_.successRedirect)
      else if (descriptor.exists(_.stayOnError))
        None
      else
        descriptor.flatMap(_.failureRedirect)
    redirect match {
      case Some(template) =>
        IO.pure(_see_other(_render_admin_redirect_template(template, app, surface, collection, operation, form, result)))
      case None =>
        if (!result.applied && descriptor.exists(_.stayOnError))
          _admin_stay_on_error_response(app, surface, collection, operation, form, result.response, fallback)
        else
          _html(fallback)
    }
  }

  private def _admin_entity_validation_error_response(
    app: String,
    entity: String,
    id: Option[String],
    values: Map[String, String],
    validation: StaticFormAppRenderer.FormValidationResult
  ): IO[HResponse[IO]] = {
    val page = id match {
      case Some(recordId) =>
        _static_form_app_renderer.renderComponentAdminEntityEdit(
          engine.runtimeSubsystem,
          app,
          entity,
          recordId,
          values,
          engine.webDescriptor,
          Some(validation),
          values.get("version")
        )
      case None =>
        _static_form_app_renderer.renderComponentAdminEntityNew(
          engine.runtimeSubsystem,
          app,
          entity,
          values,
          engine.webDescriptor,
          Some(validation)
        )
    }
    _html_status(page.getOrElse(_static_form_app_renderer.renderSystemAdmin(engine.runtimeSubsystem)), HStatus.BadRequest)
  }

  private def _admin_data_validation_error_response(
    app: String,
    data: String,
    id: Option[String],
    values: Map[String, String],
    validation: StaticFormAppRenderer.FormValidationResult
  ): IO[HResponse[IO]] = {
    val page = id match {
      case Some(recordId) =>
        _static_form_app_renderer.renderComponentAdminDataEdit(
          engine.runtimeSubsystem,
          app,
          data,
          recordId,
          values,
          engine.webDescriptor,
          Some(validation)
        )
      case None =>
        _static_form_app_renderer.renderComponentAdminDataNew(
          engine.runtimeSubsystem,
          app,
          data,
          values,
          engine.webDescriptor,
          Some(validation)
        )
    }
    _html_status(page.getOrElse(_static_form_app_renderer.renderSystemAdmin(engine.runtimeSubsystem)), HStatus.BadRequest)
  }

  private def _admin_stay_on_error_response(
    app: String,
    surface: String,
    collection: String,
    operation: String,
    form: Record,
    response: HttpResponse,
    fallback: StaticFormAppRenderer.Page
  ): IO[HResponse[IO]] = {
    val values = _form_values(form) ++ _error_values(response)
    val page =
      (surface, operation, form.getString("id")) match {
        case ("entities", "update", Some(id)) =>
          _static_form_app_renderer.renderComponentAdminEntityEdit(
            engine.runtimeSubsystem,
            app,
            collection,
            id,
            values,
            engine.webDescriptor,
            submittedVersion = values.get("version")
          )
        case ("entities", "create", _) =>
          _static_form_app_renderer.renderComponentAdminEntityNew(
            engine.runtimeSubsystem,
            app,
            collection,
            values,
            engine.webDescriptor
          )
        case ("data", "update", Some(id)) =>
          _static_form_app_renderer.renderComponentAdminDataEdit(
            engine.runtimeSubsystem,
            app,
            collection,
            id,
            values,
            engine.webDescriptor
          )
        case ("data", "create", _) =>
          _static_form_app_renderer.renderComponentAdminDataNew(
            engine.runtimeSubsystem,
            app,
            collection,
            values,
            engine.webDescriptor
          )
        case _ =>
          Some(fallback)
      }
    _html(page.getOrElse(fallback))
  }

  private def _admin_form_descriptor(
    app: String,
    surface: String,
    collection: String,
    operation: String
  ): Option[WebDescriptor.Form] =
    engine.webDescriptor.form.get(Vector(app, "admin", surface, collection, operation).mkString("."))

  private[http] def _operation_form_result(
    req: org.http4s.Request[IO],
    app: String,
    service: String,
    operation: String
  ): IO[HResponse[IO]] =
    if (_is_demo_assist_manifest_disabled(req)) {
      IO.pure(HResponse[IO](HStatus.NotFound).withEntity("Web demo assist manifest is disabled"))
    } else if (!_is_form_enabled(app, service, operation)) {
      IO.pure(HResponse[IO](HStatus.NotFound).withEntity("Operation form not found"))
    } else if (!_is_web_authorized(app, service, operation, Some(req))) {
      _forbidden_web(req, Some(app), Some(service), Some(operation))
    } else {
      val started = System.nanoTime()
      _operation_dispatch_record(app, service, operation, _query_record(req)) match {
        case Consequence.Success(query) =>
          val values = _query_values(req)
          val result = _dispatch_operation_result(
            app,
            service,
            operation,
            HttpRequest.fromPath(
              method = HttpRequest.GET,
              path = s"/${app}/${service}/${operation}",
              query = query,
              header = _development_form_header_record(req, query)
            )
          )
          _annotate_application_job(result, app, service, operation)
          val res = result.response
          _form_result_download_response(req, result) match {
            case Some(response) =>
              response
            case None =>
              _prepared_form_result_template(app, service, operation, res.code, values) match {
                case Consequence.Success(template) =>
                  val page = _static_form_app_renderer.renderFormResult(
                    _form_result_properties(
                      app,
                      service,
                      operation,
                      result,
                      values,
                      _form_page_view_context_values(req, app, service, operation, values)
                    ),
                    template
                  )
                  _html(Some(req), page, Some(app)).map { html =>
                    RuntimeDashboardMetrics.recordHtmlRequest(
                      req.method.name,
                      req.uri.path.renderString,
                      res.code,
                      (System.nanoTime() - started) / 1000000L
                    )
                    html
                  }
                case Consequence.Failure(conclusion) =>
                  _web_error_response(Some(app), conclusion, req.uri.path.renderString, req.method.name)
              }
          }
        case Consequence.Failure(conclusion) =>
          _web_error_response(Some(app), conclusion, req.uri.path.renderString, req.method.name)
      }
    }

  private def _form_result_download_response(
    req: org.http4s.Request[IO],
    result: HttpExecutionResult
  ): Option[IO[HResponse[IO]]] = {
    val values = _query_values(req)
    if (!values.get("textus.download").exists(_.equalsIgnoreCase("true")))
      None
    else {
      val source = values.getOrElse("textus.download.source", "result.body")
      val format = values.getOrElse("textus.download.format", "json")
      val filename = values.getOrElse("textus.download.filename", s"download.${_download_extension(format)}")
      Some(_download_source_json(result, source) match {
        case Right(json) =>
          IO.pure(_download_response(json, format, filename))
        case Left(message) =>
          IO.pure(
            HResponse[IO](HStatus.BadRequest)
              .withEntity(message)
              .withContentType(`Content-Type`(MediaType.text.plain, Some(Charset.`UTF-8`)))
          )
      })
    }
  }

  private def _download_source_json(
    result: HttpExecutionResult,
    source: String
  ): Either[String, Json] =
    result.response.getString match {
      case Some(body) =>
        val parsed = parse(body).toOption.orElse {
          Option.when(source == "result.body" || source == "result")(Json.fromString(body))
        }
        parsed.toRight(s"Download source is not JSON: ${source}").flatMap { json =>
          val path =
            if (source == "result.body" || source == "result")
              Vector.empty
            else if (source.startsWith("result.body."))
              source.stripPrefix("result.body.").split('.').toVector
            else if (source.startsWith("result."))
              source.stripPrefix("result.").split('.').toVector
            else
              source.split('.').toVector
          _json_at(json, path).toRight(s"Download source not found: ${source}")
        }
      case None =>
        Left("Download source has no response body.")
    }

  private def _json_at(
    json: Json,
    path: Vector[String]
  ): Option[Json] =
    path.foldLeft(Option(json)) { (z, name) =>
      z.flatMap { current =>
        current.asArray.flatMap { xs =>
          name.toIntOption.flatMap(i => xs.lift(i))
        }.orElse(current.hcursor.downField(name).focus)
      }
    }

  private def _download_response(
    json: Json,
    format: String,
    filename: String
  ): HResponse[IO] = {
    val normalized = _download_format(format)
    val payload = _download_payload(json, normalized)
    val media = MediaType.parse(_download_mime(normalized)).fold(_ => MediaType.text.plain, identity)
    HResponse[IO](HStatus.Ok)
      .withEntity(Stream.emits(payload.bytes).covary[IO])
      .withContentType(`Content-Type`(media, Option.when(payload.text)(Charset.`UTF-8`)))
      .putHeaders(Header.Raw(CIString("Content-Disposition"), s"""attachment; filename="${_download_filename(filename, normalized)}""""))
  }

  private def _download_format(format: String): String =
    format.trim.toLowerCase(java.util.Locale.ROOT) match {
      case "yml" => "yaml"
      case "excel" | "xls" => "xlsx"
      case "txt" | "line" | "lines" => "lines"
      case "text/tab-separated-values" => "tsv"
      case "text/csv" => "csv"
      case x => x
    }

  private def _download_payload(
    json: Json,
    format: String
  ): Http4sHttpServer.DownloadPayload =
    if (format == "xlsx") {
      val result = RecordExportEncoder().encode(_download_records(json), RecordFormat.Excel).TAKE
      Http4sHttpServer.DownloadPayload(result.bytes, text = false)
    } else {
      Http4sHttpServer.DownloadPayload(_download_body(json, format).getBytes(StandardCharsets.UTF_8), text = true)
    }

  private def _download_body(
    json: Json,
    format: String
  ): String =
    format match {
      case "csv" => _download_delimited(json, ",")
      case "tsv" => _download_delimited(json, "\t")
      case "ltsv" => _download_ltsv(json)
      case "yaml" => _download_yaml(json)
      case "xml" => _download_xml(json)
      case "hocon" => _download_hocon(json)
      case "lines" => _download_lines(json)
      case _ => json.spaces2
    }

  private def _download_rows(json: Json): Vector[Json] =
    json.asArray
      .orElse(json.hcursor.downField("data").focus.flatMap(_.asArray))
      .orElse(json.hcursor.downField("items").focus.flatMap(_.asArray))
      .orElse(json.hcursor.downField("result").focus.flatMap(_.asArray))
      .orElse(json.hcursor.downField("records").focus.flatMap(_.asArray))
      .getOrElse(Vector(json))

  private def _download_objects(json: Json): Vector[Map[String, Json]] =
    _download_rows(json).map { row =>
      row.asObject.map(_.toMap).getOrElse(Map("value" -> row))
    }

  private def _download_records(json: Json): Vector[Record] =
    _download_rows(json).map(_download_record)

  private def _download_record(json: Json): Record =
    json.asObject
      .map(obj => Record.create(obj.toVector.map { case (key, value) => key -> _download_json_value(value) }))
      .getOrElse(Record.create(Vector("value" -> _download_json_value(json))))

  private def _download_json_value(json: Json): Any =
    json.fold(
      jsonNull = null,
      jsonBoolean = identity,
      jsonNumber = number => number.toBigDecimal.getOrElse(BigDecimal(number.toString)),
      jsonString = identity,
      jsonArray = values => values.map(_download_json_value).toVector,
      jsonObject = obj => Record.create(obj.toVector.map { case (key, value) => key -> _download_json_value(value) })
    )

  private def _download_columns(objects: Vector[Map[String, Json]]): Vector[String] =
    objects.flatMap(_.keys).distinct

  private def _download_delimited(
    json: Json,
    separator: String
  ): String = {
    val objects = _download_objects(json)
    val columns = _download_columns(objects)
    val header = columns.map(_download_delimited_cell(_, separator)).mkString(separator)
    val rows = objects.map { row =>
      columns.map(column => _download_delimited_cell(row.get(column).map(_download_json_cell).getOrElse(""), separator)).mkString(separator)
    }
    (header +: rows).mkString("\n") + "\n"
  }

  private def _download_delimited_cell(
    value: String,
    separator: String
  ): String =
    if (separator == ",") {
      val escaped = value.replace("\"", "\"\"")
      if (escaped.exists(ch => ch == ',' || ch == '"' || ch == '\n' || ch == '\r'))
        s""""${escaped}""""
      else
        escaped
    } else {
      value.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ')
    }

  private def _download_ltsv(json: Json): String =
    _download_objects(json).map { row =>
      row.toVector.map { case (key, value) =>
        s"${_download_ltsv_label(key)}:${_download_ltsv_value(_download_json_cell(value))}"
      }.mkString("\t")
    }.mkString("\n") + "\n"

  private def _download_ltsv_label(value: String): String =
    value.map {
      case ch if ch.isLetterOrDigit || ch == '_' || ch == '-' || ch == '.' => ch
      case _ => '_'
    }

  private def _download_ltsv_value(value: String): String =
    value.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ')

  private def _download_lines(json: Json): String =
    _download_rows(json).map { row =>
      row.asObject.flatMap { obj =>
        Vector("value", "isbn", "title", "name", "label").flatMap(key => obj(key).map(_download_json_cell)).headOption
      }.getOrElse(_download_json_cell(row))
    }.mkString("\n") + "\n"

  private def _download_yaml(json: Json): String =
    _download_rows(json).map { row =>
      row.asObject.map { obj =>
        val fields = obj.toVector.map { case (key, value) =>
          s"  ${key}: ${_download_yaml_value(value)}"
        }.mkString("\n")
        s"-\n${fields}"
      }.getOrElse(s"- ${_download_yaml_value(row)}")
    }.mkString("\n") + "\n"

  private def _download_yaml_value(json: Json): String =
    json.asString
      .map(value => "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\"")
      .orElse(json.asNumber.map(_.toString))
      .orElse(json.asBoolean.map(_.toString))
      .getOrElse(json.noSpaces)

  private def _download_xml(json: Json): String = {
    val body = _download_rows(json).map { row =>
      row.asObject.map { obj =>
        val fields = obj.toVector.map { case (key, value) =>
          s"<${_download_xml_name(key)}>${_download_xml_escape(_download_json_cell(value))}</${_download_xml_name(key)}>"
        }.mkString
        s"<record>${fields}</record>"
      }.getOrElse(s"<record><value>${_download_xml_escape(_download_json_cell(row))}</value></record>")
    }.mkString
    s"""<?xml version="1.0" encoding="UTF-8"?><records>${body}</records>"""
  }

  private def _download_xml_name(value: String): String = {
    val text = value.map {
      case ch if ch.isLetterOrDigit || ch == '_' || ch == '-' || ch == '.' => ch
      case _ => '_'
    }
    if (text.headOption.exists(ch => ch.isLetter || ch == '_')) text else s"_${text}"
  }

  private def _download_xml_escape(value: String): String =
    value
      .replace("&", "&amp;")
      .replace("<", "&lt;")
      .replace(">", "&gt;")
      .replace("\"", "&quot;")

  private def _download_hocon(json: Json): String = {
    val rows = _download_objects(json).map { row =>
      val fields = row.toVector.map { case (key, value) =>
        s"${key} = ${_download_hocon_value(value)}"
      }.mkString(", ")
      s"{ ${fields} }"
    }.mkString(",\n  ")
    s"records = [\n  ${rows}\n]\n"
  }

  private def _download_hocon_value(json: Json): String =
    json.asString
      .map(value => "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\"")
      .orElse(json.asNumber.map(_.toString))
      .orElse(json.asBoolean.map(_.toString))
      .getOrElse(json.noSpaces)

  private def _download_json_cell(json: Json): String =
    json.asString
      .orElse(json.asNumber.map(_.toString))
      .orElse(json.asBoolean.map(_.toString))
      .getOrElse(json.noSpaces)

  private def _download_mime(format: String): String =
    format match {
      case "csv" => "text/csv"
      case "tsv" => "text/tab-separated-values"
      case "ltsv" | "lines" => "text/plain"
      case "yaml" => "application/yaml"
      case "xml" => "application/xml"
      case "hocon" => "application/hocon"
      case "xlsx" => RecordExportEncoder.ExcelContentType
      case _ => "application/json"
    }

  private def _download_extension(format: String): String =
    _download_format(format) match {
      case "yaml" => "yaml"
      case "xml" => "xml"
      case "hocon" => "conf"
      case "ltsv" => "ltsv"
      case "lines" => "txt"
      case "xlsx" => "xlsx"
      case "tsv" => "tsv"
      case "csv" => "csv"
      case _ => "json"
    }

  private def _download_filename(
    filename: String,
    format: String
  ): String = {
    val fallback = s"download.${_download_extension(format)}"
    val clean = filename.replace("\"", "").replace("\\", "").split('/').lastOption.getOrElse("").trim
    val base = if (clean.nonEmpty) clean else fallback
    if (base.contains(".")) base else s"${base}.${_download_extension(format)}"
  }

  private[http] def _await_operation_form_job(
    req: org.http4s.Request[IO],
    app: String,
    service: String,
    operation: String,
    jobid: String
  ): IO[HResponse[IO]] =
    if (!_is_form_enabled(app, service, operation)) {
      IO.pure(HResponse[IO](HStatus.NotFound).withEntity("Operation form not found"))
    } else if (!_is_web_authorized(app, service, operation, Some(req))) {
      _forbidden_web(req, Some(app), Some(service), Some(operation))
    } else {
      val started = System.nanoTime()
      val values = Map(
        "result.job.id" -> jobid,
        "result.job.href" -> s"/form/${app}/${service}/${operation}/jobs/${jobid}/await"
      )
      _to_plain_form_record(req).flatMap { form =>
        _operation_dispatch_form(app, service, operation, form) match {
          case Consequence.Success(baseform) =>
            val dispatchform = baseform.upsertSingle("id", jobid)
            val result = _dispatch_operation_result(
              BuiltinComponentIdentity.JOB_CONTROL.name,
              "job",
              "await_job_result",
              HttpRequest.fromPath(
                method = HttpRequest.POST,
                path = s"/${BuiltinComponentIdentity.JOB_CONTROL.name}/job/await_job_result",
                query = Record.empty,
                header = _development_form_header_record(req, form = form),
                form = dispatchform
              )
            )
            val res = result.response
            _prepared_form_result_template(app, service, operation, res.code, values) match {
              case Consequence.Success(template) =>
                val page = _static_form_app_renderer.renderFormResult(
                  _form_result_properties(
                    app,
                    service,
                    operation,
                    result,
                    values,
                    _form_page_view_context_values(req, app, service, operation, values)
                  ),
                  template
                )
                _html(page, Some(app)).map { html =>
                  RuntimeDashboardMetrics.recordHtmlRequest(
                    req.method.name,
                    req.uri.path.renderString,
                    res.code,
                    (System.nanoTime() - started) / 1000000L
                  )
                  html
                }
              case Consequence.Failure(conclusion) =>
                _web_error_response(Some(app), conclusion, req.uri.path.renderString, req.method.name)
            }
          case Consequence.Failure(conclusion) =>
            _web_error_response(Some(app), conclusion, req.uri.path.renderString, req.method.name)
        }
      }
    }

  private def _form_result_properties(
    app: String,
    service: String,
    operation: String,
    response: HttpResponse,
    values: Map[String, String],
    pagecontextvalues: Map[String, String]
  ): StaticFormAppRenderer.FormResultProperties =
    _form_result_properties(
      app,
      service,
      operation,
      HttpExecutionResult(response, RuntimeContext.ExecutionMetadata.empty),
      values,
      pagecontextvalues
    )

  private def _form_result_properties(
    app: String,
    service: String,
    operation: String,
    result: HttpExecutionResult,
    values: Map[String, String],
    pagecontextvalues: Map[String, String] = Map.empty
  ): StaticFormAppRenderer.FormResultProperties = {
    val debugvalues =
      if (_is_development_operation_mode(_operation_mode))
        values + ("textus.debug.executionPanel" -> "true")
      else
        values
    val uservalues = _without_reserved_form_result_values(debugvalues).filterNot { case (key, _) =>
      key.startsWith("pageContext.")
    }
    val untrustedpagecontextvalues = _without_reserved_form_result_values(pagecontextvalues)
    val failurevalues =
      if (result.response.code >= 400)
        HttpFailureTransportMetadata.fromHttpResponse(result.response).appStatus.map(
          "error.appStatus" -> _
        ).toMap
      else
        Map.empty[String, String]
    val pagevalues =
      uservalues ++ StaticFormAppRenderer.defaultPageViewContextValues ++ untrustedpagecontextvalues ++ failurevalues
    val uxprofile = engine.webDescriptor.operationProfile(Some(app), app, service, operation)
    StaticFormAppRenderer.FormResultProperties(
      StaticFormAppRenderer.FormPageProperties(app, service, operation, pagevalues),
      result.response.code,
      result.response.mime.value,
      result.response.getString.getOrElse(""),
      _form_result_table_columns(app, service, operation),
      engine.webDescriptor.defaultView,
      _form_result_asset_completion_options(app, service, operation).copy(uxProfile = uxprofile),
      result.metadata,
      _operation_mode,
      _form_result_field_confidentiality(app, service, operation),
      uxprofile
    )
  }

  private def _without_reserved_form_result_values(values: Map[String, String]): Map[String, String] =
    values.filterNot { case (key, _) =>
      key == "error.appStatus" || key == "query.error.appStatus"
    }

  private def _form_result_field_confidentiality(
    app: String,
    service: String,
    operation: String
  ): Map[String, org.goldenport.schema.DataConfidentiality] =
    (for {
      component <- _component(app)
      serviceDefinition <- component.protocol.services.services.find(s => NamingConventions.equivalentByNormalized(s.name, service))
      operationDefinition <- serviceDefinition.operations.operations.find(o => NamingConventions.equivalentByNormalized(o.name, operation))
    } yield {
      val request = operationDefinition.specification.request.parameters.toVector.map { p =>
        p.name -> p.confidentiality
      }.toMap
      val response =
        org.goldenport.cncf.operation.OperationConfidentiality.response(
          component,
          operationDefinition.name,
          Some(operationDefinition)
        )
      request ++ response
    }).getOrElse(Map.empty)

  private def _with_form_debug_panel_flag(values: Map[String, String]): Map[String, String] =
    if (_is_development_operation_mode(_operation_mode))
      values + ("textus.debug.executionPanel" -> "true")
    else
      values

  private def _annotate_application_job(
    result: HttpExecutionResult,
    app: String,
    service: String,
    operation: String
  ): Unit = {
    val resultjobid = FormResultMetadata.fromHttpResponse(result.response).jobId
    result.metadata.responseJobId.filter(jobid => resultjobid.contains(jobid)).foreach { jobid =>
      JobId.parse(jobid).toOption.foreach { id =>
        engine.runtimeSubsystem.jobEngine.annotateJob(
          id,
          Map(
            "web.app" -> app,
            "web.service" -> service,
            "web.operation" -> operation,
            "web.application-job" -> "true"
          ),
          Vector(s"application job: ${app}.${service}.${operation}")
        )
      }
    }
  }

  private def _form_result_asset_completion_options(
    app: String,
    service: String,
    operation: String
  ): StaticFormAppLayout.AssetCompletionOptions = {
    val assets = engine.webDescriptor.resultAssets(app, service, operation)
    StaticFormAppLayout.AssetCompletionOptions(
      autoComplete = assets.autoComplete,
      declaredCss = assets.css,
      declaredJs = assets.js,
      favicon = assets.favicon
    )
  }

  private def _form_result_table_columns(
    app: String,
    service: String,
    operation: String
  ): Map[String, Vector[StaticFormAppRenderer.TableColumn]] =
    _component(app).map { component =>
      val explicit = _all_entity_table_columns(component)
      val default = _form_result_entity_name(app, service, operation).toVector.flatMap { entityName =>
        val columns = WebTableColumnResolver.resolveEntity(component, entityName, engine.webDescriptor.defaultView)
        if (columns.isEmpty)
          Vector.empty
        else
          Vector("result.data" -> columns, "result.body.data" -> columns)
      }.toMap
      explicit ++ default
    }.getOrElse(Map.empty)

  private def _all_entity_table_columns(
    component: org.goldenport.cncf.component.Component
  ): Map[String, Vector[StaticFormAppRenderer.TableColumn]] =
    component.effectiveComponentDescriptors.flatMap(_.entityRuntimeDescriptors).flatMap { descriptor =>
      val entity = descriptor.entityName
      val views = (WebTableColumnResolver.defaultViewName +: descriptor.viewNames).distinct
      views.flatMap { view =>
        val columns = WebTableColumnResolver.resolveEntity(component, entity, view)
        if (columns.isEmpty)
          Vector.empty
        else
          Vector(
            StaticFormAppRenderer.tableColumnKey("result.data", entity, view) -> columns,
            StaticFormAppRenderer.tableColumnKey("result.body.data", entity, view) -> columns
          )
      }
    }.toMap

  private def _form_result_entity_name(
    app: String,
    service: String,
    operation: String
  ): Option[String] = {
    val fromoperation = for {
      component <- _component(app)
      serviceDefinition <- component.protocol.services.services.find(s => NamingConventions.equivalentByNormalized(s.name, service))
      operationDefinition <- serviceDefinition.operations.operations.find(o => NamingConventions.equivalentByNormalized(o.name, operation))
      datatype <- operationDefinition.response.result.headOption
      entity <- _entity_name_from_result_type(datatype.name)
    } yield entity
    fromoperation.orElse(Some(service).filter(_.nonEmpty))
  }

  private def _entity_name_from_result_type(
    name: String
  ): Option[String] = {
    val text = name.trim
    val searchresult = """SearchResult\[(.+)\]""".r
    val option = """Option\[(.+)\]""".r
    text match {
      case searchresult(entity) => Some(entity.trim)
      case option(entity) => Some(entity.trim)
      case _ => None
    }
  }

  private def _component(
    app: String
  ): Option[org.goldenport.cncf.component.Component] =
    _presentation_component(app)

  private def _is_job_experience_component(
    app: String
  ): Boolean =
    _component(app).exists(_.componentId == BuiltinComponentIdentity.JOB_CONTROL)

  private[http] def _use_endpoint(endpoint: ServerEndpointPolicy.Endpoint): this.type = {
    _endpoint = endpoint
    this
  }

  private def _form_transition_response(
    app: String,
    service: String,
    operation: String,
    form: Record,
    response: HttpResponse,
    properties: StaticFormAppRenderer.FormResultProperties
  ): IO[HResponse[IO]] = {
    val descriptor = _form_descriptor(app, service, operation)
    val ok = response.code >= 200 && response.code < 400
    val redirect =
      if (ok)
        descriptor.flatMap(_.successRedirect).orElse(_job_experience_form_redirect(app, service, operation, form))
      else if (descriptor.exists(_.stayOnError))
        None
      else
        descriptor.flatMap(_.failureRedirect)
    val generated = redirect match {
      case Some(template) =>
        val redirectresponse = _see_other(
          _render_redirect_template(template, app, service, operation, form, response, properties.executionMetadata)
        )
        val messagekey =
          if (ok) descriptor.flatMap(_.successMessageKey)
          else descriptor.flatMap(_.failureMessageKey)
        IO.pure(messagekey.flatMap(key => _flash_cookie(
          _dispatch_component_segment(app),
          if (ok) "success" else "danger",
          key
        ))
          .fold(redirectresponse)(redirectresponse.addCookie))
      case None =>
        if (!ok && descriptor.exists(_.stayOnError))
          _html(_static_form_app_renderer.renderOperationForm(
            engine.runtimeSubsystem,
            app,
            service,
            operation,
            engine.webDescriptor,
            _with_form_debug_panel_flag(_operation_form_values_for_rerender(app, service, operation, form) ++ _error_values(response, properties.executionMetadata)),
            operationMode = _operation_mode,
            showExecutionDebugPanel = true
          ).getOrElse(_static_form_app_renderer.renderFormResult(properties)), Some(app))
        else
          _prepared_form_result_template(app, service, operation, response.code, properties.page.values) match {
            case Consequence.Success(template) =>
              _html(_static_form_app_renderer.renderFormResult(
                properties,
                template
              ), Some(app))
            case Consequence.Failure(conclusion) =>
              _web_error_response(Some(app), conclusion, s"/form/${app}/${service}/${operation}")
          }
    }
    if (_is_job_experience_command(app, service, operation))
      _job_experience_private(
        if (ok)
          generated
        else
          generated.map(_.withStatus(
            org.http4s.Status.fromInt(response.code).toOption.getOrElse(HStatus.InternalServerError)
          ))
      )
    else generated
  }

  private def _is_job_experience_command(
    app: String,
    service: String,
    operation: String
  ): Boolean =
    _is_job_experience_component(app) &&
      NamingConventions.equivalentByNormalized(service, "job_experience") &&
      (NamingConventions.equivalentByNormalized(operation, "control_job_experience") ||
        NamingConventions.equivalentByNormalized(operation, "mark_notification_read")) &&
      _job_experience_operation_is_installed(service, operation)

  private def _job_experience_operation_is_installed(
    service: String,
    operation: String
  ): Boolean =
    engine.runtimeSubsystem.findComponent(BuiltinComponentIdentity.JOB_CONTROL).exists { component =>
      component.protocol.services.services.exists { definition =>
        NamingConventions.equivalentByNormalized(definition.name, service) &&
          definition.operations.operations.exists(value =>
            NamingConventions.equivalentByNormalized(value.name, operation)
          )
      }
    }

  private def _job_experience_form_redirect(
    app: String,
    service: String,
    operation: String,
    form: Record
  ): Option[String] =
    if (!_is_job_experience_component(app) ||
      !NamingConventions.equivalentByNormalized(service, "job_experience"))
      None
    else if (NamingConventions.equivalentByNormalized(operation, "control_job_experience")) {
        for {
          id <- form.getString("id").flatMap(JobId.parse(_).toOption)
          scope <- JobExperienceQueryCodec.parseScope(form.getString("scope"), form.getString("application")).toOption
        } yield JobExperienceWebSupport.detailPath(scope, id)
    } else if (NamingConventions.equivalentByNormalized(operation, "mark_notification_read")) {
        form.getString("application").filter(_.trim.nonEmpty)
          .flatMap(JobExperienceScope.normalizedApplication(_).toOption)
          .map(value => JobExperienceWebSupport.notificationPath(Some(value)))
          .orElse(Some(JobExperienceWebSupport.notificationPath(None)))
    } else None

  private[http] def _form_result_static_template(
    app: String,
    service: String,
    operation: String,
    status: Int,
    values: Map[String, String] = Map.empty
  ): Option[String] =
    _form_result_static_template_c(app, service, operation, status, values).toOption.flatten

  private def _form_result_static_template_c(
    app: String,
    service: String,
    operation: String,
    status: Int,
    values: Map[String, String] = Map.empty
  ): Consequence[Option[String]] = {
    val page = _form_result_template_page(service, operation, values)
    val webappname = _form_result_web_app(app, page)
    val composesubsystemarticle = _compose_subsystem_article(webappname, page)
    val contentscope =
      if (composesubsystemarticle) WebTemplatePartScope.ComponentContent else WebTemplatePartScope.Default
    val candidates = for {
      root <- _web_resource_roots(contentscope, Some(app))
      candidate <- _form_result_template_candidates(webappname, service, operation, status, values)
      content <- root.readText(candidate).toVector
    } yield content
    candidates.headOption match {
      case Some(content) =>
        _compose_web_template(
          webappname,
          page,
          content,
          _form_layout(app, service, operation),
          allowimplicitdefault = true,
          subsystemshel = composesubsystemarticle,
          requirelayout = composesubsystemarticle,
          componentname = Some(app)
        ).map(x => Some(x.html))
      case None =>
        Consequence.success(None)
    }
  }

  private[http] def _prepared_form_result_template(
    app: String,
    service: String,
    operation: String,
    status: Int,
    values: Map[String, String] = Map.empty
  ): Consequence[Option[String]] =
    _form_result_static_template_c(app, service, operation, status, values).flatMap {
      case Some(template) =>
        Consequence.success(Some(template))
      case None =>
        _form_descriptor(app, service, operation).flatMap(_.resultTemplate) match {
          case Some(template) =>
            val page = _form_result_template_page(service, operation, values)
            val webappname = _form_result_web_app(app, page)
            val composesubsystemarticle = _compose_subsystem_article(webappname, page)
            _compose_web_template(
              webappname,
              page,
              template,
              _form_layout(app, service, operation),
              allowimplicitdefault = true,
              subsystemshel = composesubsystemarticle,
              requirelayout = composesubsystemarticle,
              componentname = Some(app)
            ).map(x => Some(x.html))
          case None =>
            Consequence.success(None)
        }
    }

  private def _form_result_web_app(
    componentname: String,
    page: Vector[String]
  ): String =
    engine.webDescriptor.routeAppForComponentPage(componentname, page).getOrElse(componentname)

  private[http] def _form_result_template_candidates(
    app: String,
    service: String,
    operation: String,
    status: Int,
    values: Map[String, String] = Map.empty
  ): Vector[Path] = {
    val operationpath = org.goldenport.cncf.naming.NamingConventions.toNormalizedSegment(operation)
    val servicepath = org.goldenport.cncf.naming.NamingConventions.toNormalizedSegment(service)
    val apppath = org.goldenport.cncf.naming.NamingConventions.toNormalizedSegment(app)
    val suffixes =
      if (status >= 200 && status < 400)
        Vector(status.toString, "success")
      else
        Vector(status.toString, "error")
    val routelocaloperation = suffixes.flatMap { suffix =>
      val filename = s"${operationpath}__${suffix}.html"
      Vector(
        Paths.get(apppath, servicepath, filename),
        Paths.get(apppath, filename)
      )
    }
    val routelocalcommon = suffixes.flatMap { suffix =>
      val common = s"__${suffix}.html"
      Vector(
        Paths.get(apppath, servicepath, common),
        Paths.get(apppath, common)
      )
    }
    val pagelocal = _form_result_page(values).toVector.flatMap { page =>
      suffixes.flatMap { suffix =>
        Vector(
          Paths.get(apppath, s"${page}__${suffix}.html"),
          Paths.get(s"${page}__${suffix}.html")
        )
      }
    }
    val common = suffixes.flatMap { suffix =>
      val filename = s"${operationpath}__${suffix}.html"
      val common = s"__${suffix}.html"
      Vector(
        Paths.get(filename),
        Paths.get(common)
      )
    }
    pagelocal ++ routelocaloperation ++ routelocalcommon ++ common
  }

  private def _form_result_page(
    values: Map[String, String]
  ): Option[String] =
    values.get("textus.form.page")
      .orElse(values.get("cncf.form.page"))
      .orElse(values.get("pageContext.page"))
      .map(_.trim)
      .filterNot(_ == "index")
      .filter(_.nonEmpty)
      .map(_.stripSuffix(".html"))
      .filter(_safe_form_result_page_name)
      .map(org.goldenport.cncf.naming.NamingConventions.toNormalizedSegment)

  private def _form_result_template_page(
    service: String,
    operation: String,
    values: Map[String, String]
  ): Vector[String] =
    _form_result_page(values)
      .map(Vector(_))
      .getOrElse(Vector(
        org.goldenport.cncf.naming.NamingConventions.toNormalizedSegment(service),
        org.goldenport.cncf.naming.NamingConventions.toNormalizedSegment(operation)
      ))

  private def _safe_form_result_page_name(
    name: String
  ): Boolean =
    name.forall { c =>
      c.isLetterOrDigit || c == '-' || c == '_' || c == '.'
    }

  private def _form_result_page_values(
    form: Record
  ): Map[String, String] =
    _form_values(form).filter { case (k, _) =>
      k == "textus.form.page" || k == "cncf.form.page"
    }

  private[http] def _web_error_template(
    app: Option[String],
    status: Int
  ): Option[String] =
    _web_resource_roots().view.flatMap { root =>
      _web_error_template_candidates(app, status).flatMap { candidate =>
        root.readText(candidate)
      }
    }.headOption

  private[http] def _web_error_template_candidates(
    app: Option[String],
    status: Int
  ): Vector[Path] = {
    val statusname = s"__${status}.html"
    val errorname = "__error.html"
    val apppath = app.map(org.goldenport.cncf.naming.NamingConventions.toNormalizedSegment)
    apppath.toVector.flatMap { x =>
      Vector(Paths.get(x, statusname), Paths.get(x, errorname))
    } ++ Vector(Paths.get(statusname), Paths.get(errorname))
  }

  private[http] def _web_resource_roots(): Vector[WebResourceRoot] =
    _web_descriptor_config_root().toVector ++
      _component_web_roots() ++
      _subsystem_descriptor_web_root().toVector

  private def _web_resource_roots(
    scope: WebTemplatePartScope,
    componentname: Option[String] = None
  ): Vector[WebResourceRoot] =
    scope match {
      case WebTemplatePartScope.Default =>
        componentname.map(name => _component_content_web_roots(Some(name))).getOrElse(_web_resource_roots())
      case WebTemplatePartScope.ComponentContent => _component_content_web_roots(componentname)
      case WebTemplatePartScope.SubsystemShell => _subsystem_shell_web_roots()
    }

  private[http] def _component_content_web_roots(
    componentname: Option[String] = None
  ): Vector[WebResourceRoot] =
    componentname.map(_component_web_roots).getOrElse(_component_web_roots()) ++
      _web_descriptor_config_root().toVector ++
      _subsystem_descriptor_web_root().toVector

  private[http] def _subsystem_shell_web_roots(): Vector[WebResourceRoot] =
    _explicit_shell_owner_web_roots().getOrElse(
      _web_descriptor_config_root().toVector ++
        _subsystem_descriptor_web_root().toVector ++
        _single_component_web_root_for_deemed_subsystem()
    )

  private def _explicit_shell_owner_web_roots(): Option[Vector[WebResourceRoot]] =
    engine.webDescriptor.shellComponentName.map(_component_web_roots)

  private def _validate_explicit_shell_owner(): Consequence[Unit] =
    engine.webDescriptor.shellComponentName match {
      case Some(componentName) if _component_web_roots(componentName).isEmpty =>
        Consequence.resourceInvalid(
          s"Static Form subsystem shell component Web root not found: ${componentName}",
          Cause.Kind.Inconsistency,
          Seq(
            Descriptor.Facet.Component(componentName),
            Descriptor.Facet.State("subsystem-shell-owner-missing-web-root")
          )
        )
      case _ =>
        Consequence.success(())
    }

  private def _single_component_web_root_for_deemed_subsystem(): Vector[WebResourceRoot] = {
    val componentroots = engine.runtimeSubsystem.components.map(_component_web_roots).filter(_.nonEmpty)
    componentroots match {
      case Vector(roots) => roots
      case _ => Vector.empty
    }
  }

  private[http] def _component_web_roots(): Vector[WebResourceRoot] =
    engine.runtimeSubsystem.components
      .groupBy(_.componentId)
      .values
      .toVector
      .sortBy(_.headOption.map(_.componentId.name).getOrElse(""))
      .flatMap(_highest_priority_components)
      .flatMap(_component_web_roots)

  private[http] def _component_web_roots(
    componentname: String
  ): Vector[WebResourceRoot] = {
    val candidates = _select_components(componentname)
    val active = _highest_priority_components(candidates)
    active
      .flatMap(_component_web_roots)
  }

  private def _highest_priority_components(
    components: Vector[org.goldenport.cncf.component.Component]
  ): Vector[org.goldenport.cncf.component.Component] =
    if (components.isEmpty)
      components
    else {
      val priority = components.map(_component_origin_priority).max
      components.filter(component => _component_origin_priority(component) == priority)
    }

  private def _presentation_component(
    selector: String
  ): Option[org.goldenport.cncf.component.Component] = {
    val candidates = _highest_priority_components(_select_components(selector))
    candidates
      .find(_.instanceMetadata.exists(_.isDefault))
      .orElse(candidates.find(_.instanceId.instance == "default"))
      .orElse(candidates.sortBy(_.instanceId.canonicalKey).headOption)
  }

  private def _canonicalize_presentation_component_request(
    request: HttpRequest
  ): HttpRequest =
    request.path.segments.headOption.flatMap(_presentation_component) match {
      case Some(component) =>
        SecurityAuthenticationProvenance.inheritCredentialTransports(
          request, request.copy(path = HttpPath(component.componentId.name +: request.path.segments.tail)))
      case None => request
    }

  private def _component_origin_priority(
    component: org.goldenport.cncf.component.Component
  ): Int = {
    val origin = component.origin.label
    if (origin == "main") 600
    else if (origin == "component-dev-dir" || origin.startsWith("component-dev-dir:")) 500
    else if (origin.contains(":sar:") || origin.contains(":sar-dir:")) 400
    else if (origin.contains(":car:") || origin.contains(":car-dir:")) 300
    else if (origin == "builtin") 200
    else 0
  }

  private def _component_web_roots(
    component: org.goldenport.cncf.component.Component
  ): Vector[WebResourceRoot] =
    (_configured_component_dev_dir_web_roots(component) ++
      component.artifactMetadata.toVector
      .flatMap(_.archivePath)
      .map(path => Paths.get(path).toAbsolutePath.normalize)
      .distinct
      .flatMap { path =>
        if (WebResourceRoot.isArchiveFile(path))
          Vector(WebResourceRoot.archive(path))
        else
          Vector(
            path.resolve("car.d").resolve("web"),
            path.resolve("src").resolve("main").resolve("web"),
            path.resolve("web")
          ).filter(Files.isDirectory(_)).map(WebResourceRoot.directory)
      }).distinct

  private def _select_components(
    selector: String
  ): Vector[org.goldenport.cncf.component.Component] =
    ComponentIdentityCompatibilityAdapter.resolveAliases(
      selector,
      ComponentIdentityCompatibilityAdapter.runtimeAliasCandidates(engine.runtimeSubsystem.components),
      ComponentIdentityCompatibilityAdapter.Surface.WebPath
    ) match {
      case result: ComponentIdentityCompatibilityAdapter.Canonical =>
        engine.runtimeSubsystem.components.filter(_.componentId == result.componentid)
      case result: ComponentIdentityCompatibilityAdapter.Adapted =>
        engine.runtimeSubsystem.globalRuntimeContextOption.foreach(
          context => ComponentIdentityCompatibilityObserver.observe(
            context.assemblyReport,
            result.notice
          )
        )
        engine.runtimeSubsystem.components.filter(_.componentId == result.componentid)
      case _: ComponentIdentityCompatibilityAdapter.Rejected => Vector.empty
    }

  private def _configured_component_dev_dir_web_roots(
    component: org.goldenport.cncf.component.Component
  ): Vector[WebResourceRoot] =
    _configured_component_dev_dirs()
      .filter(_configured_component_dev_dir_matches(component, _))
      .flatMap { path =>
        Vector(
          path.resolve("src").resolve("main").resolve("web"),
          path.resolve("web")
        ).filter(Files.isDirectory(_)).map(WebResourceRoot.directory)
      }

  private def _configured_component_dev_dirs(): Vector[Path] =
    engine.runtimeComponentDevDirs.getOrElse(Vector(
      RuntimeConfig.componentDevDirKey,
      "cncf.component.dev.dir"
    ).flatMap(key => RuntimeConfig.getString(engine.runtimeSubsystem.configuration, key).toVector)
      .flatMap(_.split(",").toVector.map(_.trim).filter(_.nonEmpty))
      .map { value =>
        if (value.startsWith("component-dev-dir:"))
          value.stripPrefix("component-dev-dir:").trim
        else
          value
      }
      .filter(_.nonEmpty)
      .map(path => Paths.get(path).toAbsolutePath.normalize)
      .distinct)

  private def _configured_component_dev_dir_matches(
    component: org.goldenport.cncf.component.Component,
    path: Path
  ): Boolean = {
    _select_components(path.getFileName.toString).exists(_.componentId == component.componentId)
  }

  private[http] def _web_app_asset_content(
    webappname: String,
    assetname: String
  ): Option[(BinaryBag, MediaType)] =
    _web_app_asset_content(None, webappname, Vector(assetname))

  private[http] def _web_app_asset_content(
    webappname: String,
    assetpath: Vector[String]
  ): Option[(BinaryBag, MediaType)] =
    _web_app_asset_content(None, webappname, assetpath)

  private[http] def _web_app_asset_content(
    componentname: Option[String],
    webappname: String,
    assetpath: Vector[String]
  ): Option[(BinaryBag, MediaType)] =
    _web_app_asset_candidates(webappname, assetpath, componentname).view.flatMap { path =>
      _component_content_web_roots(componentname).view.flatMap { root =>
        root.readBinary(path).map(_ -> _asset_media_type(assetpath.lastOption.getOrElse("")))
      }
    }.headOption

  private def _component_document_entries(
    componentname: String
  ): Vector[StaticFormAppRenderer.DocumentLink] =
    (_component_manual_document_candidates.view.flatMap { case (title, path) =>
      _component_manual_document_content(componentname, path).map { _ =>
        StaticFormAppRenderer.DocumentLink(title, s"/man/${NamingConventions.toNormalizedSegment(componentname)}/${path.map(_escape_uri_path_segment).mkString("/")}")
      }
    } ++ _component_web_document_candidates.view.flatMap { case (title, path) =>
      _component_web_document_content(componentname, path).map { _ =>
        StaticFormAppRenderer.DocumentLink(title, s"/man/${NamingConventions.toNormalizedSegment(componentname)}/${path.map(_escape_uri_path_segment).mkString("/")}")
      }
    }).toVector.distinctBy(_.href)

  private def _component_document_content(
    componentname: String,
    documentpath: Vector[String]
  ): Option[(BinaryBag, MediaType)] =
    _component_manual_document_content(componentname, documentpath).
      orElse(_component_web_document_content(componentname, documentpath))

  private def _component_manual_document_content(
    componentname: String,
    documentpath: Vector[String]
  ): Option[(BinaryBag, MediaType)] =
    _component_manual_roots(componentname).view.flatMap { root =>
      root.readBinary(_relative_path(documentpath)).map(_ -> _asset_media_type(documentpath.lastOption.getOrElse("")))
    }.headOption

  private def _component_web_document_content(
    componentname: String,
    documentpath: Vector[String]
  ): Option[(BinaryBag, MediaType)] =
    _component_document_storage_candidates(documentpath).view.flatMap { path =>
      _component_web_roots(componentname).view.flatMap { root =>
        root.readBinary(path).map(_ -> _asset_media_type(documentpath.lastOption.getOrElse("")))
      }
    }.headOption

  private def _component_manual_document_candidates: Vector[(String, Vector[String])] =
    _component_manual_document_candidates(
      "Reference Manual",
      Vector("index", "reference-manual", "reference")
    ) ++ _component_manual_document_candidates("User Guide", Vector("user-guide"))

  private def _component_manual_document_candidates(
    title: String,
    stems: Vector[String]
  ): Vector[(String, Vector[String])] =
    stems.flatMap { stem =>
      Vector("md", "markdown", "adoc", "asciidoc", "dox", "html").map { extension =>
        title -> Vector(s"${stem}.${extension}")
      }
    }

  private def _component_web_document_candidates: Vector[(String, Vector[String])] =
    Vector(
      "User Guide" -> Vector("user-guide.html"),
      "User Guide" -> Vector("user-guide.md"),
      "User Guide" -> Vector("user-guide.pdf"),
      "Reference Manual" -> Vector("reference-manual.html"),
      "Reference Manual" -> Vector("reference-manual.md"),
      "Reference Manual" -> Vector("reference-manual.pdf"),
      "Packaged Specification" -> Vector("specification.html"),
      "Packaged Specification" -> Vector("specification.md"),
      "Packaged Specification" -> Vector("specification.pdf"),
      "README" -> Vector("README.md")
    )

  private[http] def _component_manual_roots(
    componentname: String
  ): Vector[WebResourceRoot] = {
    val candidates = _select_components(componentname)
    _highest_priority_components(candidates).flatMap(_component_manual_roots)
  }

  private def _component_manual_roots(
    component: org.goldenport.cncf.component.Component
  ): Vector[WebResourceRoot] =
    (_configured_component_dev_dirs().
      filter(_configured_component_dev_dir_matches(component, _)).
      flatMap { path =>
        Vector(
          path.resolve("src").resolve("main").resolve("car").resolve("manual"),
          path.resolve("manual")
        ).filter(Files.isDirectory(_)).map(WebResourceRoot.directory)
      } ++ component.artifactMetadata.toVector.
      flatMap(_.archivePath).
      map(path => Paths.get(path).toAbsolutePath.normalize).
      distinct.
      flatMap { path =>
        if (WebResourceRoot.isArchiveFile(path))
          Vector(WebResourceRoot.archiveSubtree(path, Vector("manual")))
        else
          Vector(
            path.resolve("car.d").resolve("manual"),
            path.resolve("src").resolve("main").resolve("car").resolve("manual"),
            path.resolve("manual")
          ).filter(Files.isDirectory(_)).map(WebResourceRoot.directory)
      }).distinct

  private def _component_document_storage_candidates(
    documentpath: Vector[String]
  ): Vector[Path] =
    Vector(
      _relative_path("documents" +: documentpath),
      _relative_path("docs" +: documentpath)
    )

  private def _web_app_asset_candidates(
    webappname: String,
    assetpath: Vector[String],
    componentname: Option[String] = None
  ): Vector[Path] = {
    val webapppath = org.goldenport.cncf.naming.NamingConventions.toNormalizedSegment(webappname)
    val flat = Vector(
      _relative_path("assets" +: assetpath),
      _relative_path(webapppath +: "assets" +: assetpath)
    )
    val appnamed = flat.reverse
    if (_is_flat_web_root_app(webappname, componentname)) flat else appnamed
  }

  private[http] def _web_global_asset_content(
    assetname: String
  ): Option[(BinaryBag, MediaType)] =
    _web_global_asset_content(Vector(assetname))

  private[http] def _web_global_asset_content(
    assetpath: Vector[String]
  ): Option[(BinaryBag, MediaType)] =
    _web_resource_roots().view.flatMap { root =>
      val path = _relative_path("assets" +: assetpath)
      root.readBinary(path).map(_ -> _asset_media_type(assetpath.lastOption.getOrElse("")))
    }.headOption

  private[http] def _favicon(): IO[HResponse[IO]] =
    _favicon_content() match {
      case Some((content, mediaType)) =>
        _asset_response(content, mediaType)
      case None =>
        IO.pure(HResponse[IO](HStatus.NotFound).withEntity("Favicon not found"))
    }

  private[http] def _favicon_content(): Option[(BinaryBag, MediaType)] =
    engine.webDescriptor.assets.favicon
      .flatMap(_web_asset_href_content)
      .orElse(_web_global_asset_content(Vector("favicon.ico")))
      .orElse(_web_global_asset_content(Vector("favicon.svg")))
      .orElse(_web_global_asset_content(Vector("favicon.png")))

  private def _web_asset_href_content(
    href: String
  ): Option[(BinaryBag, MediaType)] = {
    val clean = href.trim.takeWhile(c => c != '?' && c != '#')
    val segments = clean.split("/").toVector.filter(_.nonEmpty)
    segments match {
      case Vector("web", "assets", tail*) if tail.nonEmpty =>
        _web_global_asset_content(tail.toVector)
      case Vector("web", component, app, "assets", tail*) if tail.nonEmpty =>
        _web_app_asset_content(Some(component), app, tail.toVector)
      case Vector("web", app, "assets", tail*) if tail.nonEmpty =>
        engine.webDescriptor.webRouteFor(Vector("web", app)) match {
          case Some(route) if route.remainingPath.isEmpty =>
            _web_app_asset_content(
              Some(route.target.normalizedComponent),
              route.target.normalizedApp,
              tail.toVector
            )
          case _ => None
        }
      case _ =>
        None
    }
  }

  private[http] def _web_app_static_html_content(
    webappname: String,
    page: Vector[String]
  ): Option[String] =
    _web_app_static_html_content(None, webappname, page)

  private[http] def _web_app_static_html_content(
    componentname: Option[String],
    webappname: String,
    page: Vector[String]
  ): Option[String] =
    if (!_safe_web_page_path(page))
      None
    else
      _web_app_static_html_candidates(webappname, page, componentname).view.flatMap { path =>
        _component_content_web_roots(componentname).view.flatMap(_.readText(path))
      }.headOption

  private[http] def _web_app_static_page(
    componentname: Option[String],
    webappname: String,
    page: Vector[String],
    content: String,
    req: org.http4s.Request[IO]
  ): Consequence[StaticFormAppRenderer.Page] =
    _web_app_static_page(componentname, webappname, page, content, Some(req))

  private[http] def _web_app_static_page(
    componentname: Option[String],
    webappname: String,
    page: Vector[String],
    content: String,
    req: Option[org.http4s.Request[IO]] = None
  ): Consequence[StaticFormAppRenderer.Page] = {
    val fullhtmldocument = _static_form_app_renderer.isHtmlDocumentTemplate(content)
    val sourcehastextusmarkup =
      _static_form_app_renderer.hasTextusMarkup(content) || _has_textus_include(content)
    val composesubsystemarticle =
      _compose_subsystem_article(webappname, page) &&
        !fullhtmldocument
    _compose_web_template(
      webappname,
      page,
      content,
      _static_page_layout(webappname, page),
      allowimplicitdefault = !fullhtmldocument,
      subsystemshel = composesubsystemarticle,
      requirelayout = composesubsystemarticle,
      componentname = componentname
    ).flatMap { composed =>
      val expandedhtml = req.map { request =>
        _web_operation_result_inline_content(
          Some(request),
          componentname.getOrElse(webappname),
          webappname,
          page,
          composed.html
        )
      }.getOrElse(composed.html)
      _static_page_view_context(req, componentname, webappname, page).map { pagecontext =>
        val needstemplaterendering =
          pagecontext.execution.nonEmpty ||
            composed.appliedlayout ||
            sourcehastextusmarkup ||
            _static_form_app_renderer.hasTextusMarkup(expandedhtml) ||
            _has_textus_include(expandedhtml) ||
            (!_static_form_app_renderer.isHtmlDocumentTemplate(expandedhtml) && _has_property_placeholder(expandedhtml))
        def _render_page_(context: WebPageContext): StaticFormAppRenderer.Page =
          if (needstemplaterendering)
            _static_form_app_renderer.renderStaticTemplate(
              engine.runtimeSubsystem,
              componentname.getOrElse(webappname),
              webappname,
              page,
              expandedhtml,
              _web_app_asset_completion(webappname),
              context,
              engine.webDescriptor
            )
          else
            StaticFormAppRenderer.Page(expandedhtml)

        val rendered = _render_page_(pagecontext)
        val secured = req.filter(_ => _requires_form_csrf(rendered.body)) match {
          case Some(request) =>
            val csrf = _web_csrf_context(request)
            val securecontext = pagecontext.copy(values = pagecontext.values + ("csrf" -> csrf.token))
            _with_csrf_cookie(_render_page_(securecontext), csrf)
          case None =>
            rendered
        }
        secured.copy(cachePolicy = Some(_static_web_page_cache_policy(pagecontext, req, secured)))
      }
    }
  }

  private[http] def _web_app_static_page(
    webappname: String,
    page: Vector[String],
    content: String
  ): Consequence[StaticFormAppRenderer.Page] =
    _web_app_static_page(None, webappname, page, content)

  private def _page_view_context(
    req: Option[org.http4s.Request[IO]],
    webappname: String,
    page: Vector[String],
    executioncontext: Option[ExecutionContext] = None,
    execution: Option[WebExecutionProjection] = None
  ): WebPageContext = {
    val sessionid = req.flatMap(_session_id_(_))
    val subject = req.map(r => _web_authorization_subject(Some(r), _operation_security_policy))
    val authenticated = subject.exists(_.authenticated)
    val capabilities = subject.map(_.normalized.capabilities.toVector.sorted.mkString(",")).getOrElse("")
    val jobcounts =
      if (authenticated)
        req.flatMap(_application_job_badge_counts(_, webappname)).getOrElse(Http4sHttpServer.JobBadgeCounts.empty)
      else
        Http4sHttpServer.JobBadgeCounts.empty
    val queryvalues = _page_query_context_values(req)
    val base = WebPageContext(queryvalues ++ Map(
      "pageContext.session.authenticated" -> authenticated.toString,
      "pageContext.session.loginHidden" -> (if (authenticated) "hidden" else ""),
      "pageContext.session.signupHidden" -> (if (authenticated) "hidden" else ""),
      "pageContext.session.logoutHidden" -> (if (authenticated) "" else "hidden"),
      "pageContext.session.displayName" -> "",
      "pageContext.session.cookieName" -> _session_cookie_name,
      "pageContext.jobs.activeCount" -> jobcounts.active.toString,
      "pageContext.jobs.unconfirmedCount" -> jobcounts.unconfirmed.toString,
      "pageContext.jobs.visible" -> authenticated.toString,
      "pageContext.jobs.hidden" -> (if (authenticated) "" else "hidden"),
      "pageContext.jobs.activeBadgeHidden" -> (if (authenticated && jobcounts.active > 0) "" else "hidden"),
      "pageContext.jobs.unconfirmedBadgeHidden" -> (if (authenticated && jobcounts.unconfirmed > 0) "" else "hidden"),
      "pageContext.security.capabilities" -> capabilities,
      "pageContext.app" -> webappname,
      "pageContext.page" -> (if (page.isEmpty) "index" else page.mkString("/"))
    ))
    base.merge(_page_context_from_providers(req, webappname, page, sessionid, authenticated, executioncontext, execution))
  }

  private def _static_page_view_context(
    req: Option[org.http4s.Request[IO]],
    componentname: Option[String],
    webappname: String,
    page: Vector[String]
  ): Consequence[WebPageContext] =
    req match {
      case None =>
        Consequence.success(_page_view_context(req, webappname, page))
      case Some(request) =>
        val queryvalues = _query_values(request)
        _static_request_execution_context(request, componentname.orElse(Some(webappname))).flatMap { resolvedexecution =>
          WebExecutionRuntimeProjection.resolve(
            resolvedexecution.resolution,
            resolvedexecution.executioncontext,
            WebExecutionRuntimeRequest(
              displayLocale = queryvalues.get("lang").orElse(queryvalues.get("locale")),
              displayTimezone = queryvalues.get("timezone").orElse(queryvalues.get("timeZone")),
              acceptLanguage = _request_header_value(request, "Accept-Language")
            )
          ).map { projection =>
          val messages = WebMessageCatalogRuntime.resolve(
            engine.runtimeSubsystem,
            webappname,
            java.util.Locale.forLanguageTag(projection.locale),
            resolvedexecution.executioncontext.runtime.context.i18n.locale,
            resolvedexecution.executioncontext.runtime.context.i18n.messages
          )
          val flashvalues = _web_flash_context_values(request, componentname.getOrElse(webappname), messages)
          val pagecontext = _page_view_context(
            req,
            webappname,
            page,
            Some(resolvedexecution.executioncontext),
            Some(projection)
          )
          pagecontext.copy(values = pagecontext.values ++ flashvalues)
            ._with_messages(messages)
            ._with_execution(projection)
          }
        }.recoverWith {
          case _ if _is_unauthenticated_static_page_request(request) =>
            _anonymous_static_page_execution_context(componentname, webappname).flatMap { executioncontext =>
              WebExecutionResolutionPolicy
                .resolveForRuntimeSubsystem(engine.runtimeSubsystem)
                .flatMap { resolution =>
                  WebExecutionRuntimeProjection.resolve(
                    resolution,
                    executioncontext,
                    WebExecutionRuntimeRequest(
                      displayLocale = queryvalues.get("lang").orElse(queryvalues.get("locale")),
                      displayTimezone = queryvalues.get("timezone").orElse(queryvalues.get("timeZone")),
                      acceptLanguage = _request_header_value(request, "Accept-Language")
                    )
                  )
                }
                .map { projection =>
                  val messages = WebMessageCatalogRuntime.resolve(
                    engine.runtimeSubsystem,
                    webappname,
                    java.util.Locale.forLanguageTag(projection.locale),
                    executioncontext.runtime.context.i18n.locale,
                    executioncontext.runtime.context.i18n.messages
                  )
                  val flashvalues = _web_flash_context_values(
                    request,
                    componentname.getOrElse(webappname),
                    messages
                  )
                  val pagecontext = _page_view_context(
                    Some(request),
                    webappname,
                    page,
                    Some(executioncontext),
                    Some(projection)
                  )
                  pagecontext.copy(values = pagecontext.values ++ flashvalues)
                    ._with_messages(messages)
                    ._with_execution(projection)
                }
            }
        }
    }

  private def _anonymous_static_page_execution_context(
    componentname: Option[String],
    webappname: String
  ): Consequence[ExecutionContext] = {
    val ingress = componentname.orElse(Some(webappname)).flatMap(_component) match {
      case Some(component) =>
        IngressSecurityResolver.resolve(component.logic.executionContext(), Map.empty[String, String])
      case None =>
        IngressSecurityResolver.resolve(Map.empty[String, String])
    }
    ingress.map(_.executionContext)
  }

  private def _web_flash_context_values(
    req: org.http4s.Request[IO],
    componentname: String,
    messages: Map[String, String]
  ): Map[String, String] = {
    val component = _dispatch_component_segment(componentname)
    val allowedkeys = engine.webDescriptor.form.iterator.collect {
      case (selector, form)
          if selector.split("\\.", 2).headOption
            .exists(x => _dispatch_component_segment(x) == component) =>
        form.successMessageKey.toVector ++ form.failureMessageKey.toVector
    }.flatten.toSet
    val flash = req.cookies
      .find(_.name == WebFlash.cookieName(component))
      .flatMap(cookie => WebFlash.decode(cookie.content))
      .filter(value => allowedkeys.contains(value.messageKey))
      .flatMap(value => messages.get(value.messageKey).map(value -> _))
    flash.map { case (value, message) =>
      Map(
        "pageContext.flash.present" -> "true",
        "pageContext.flash.hidden" -> "",
        "pageContext.flash.variant" -> value.variant,
        "pageContext.flash.messageKey" -> value.messageKey,
        "pageContext.flash.message" -> message
      )
    }.getOrElse(Map.empty)
  }

  private def _is_unauthenticated_static_page_request(
    request: org.http4s.Request[IO]
  ): Boolean =
    engine.runtimeSubsystem.executionProfileC.toOption.exists(
      _.currentUserEvidence == SubsystemCurrentUserEvidence.Authenticated
    ) &&
      _session_id_(request).isEmpty &&
      _request_header_value(request, "Authorization").isEmpty

  private def _page_query_context_values(
    req: Option[org.http4s.Request[IO]]
  ): Map[String, String] =
    req.map { request =>
      val params = request.uri.query.params.toMap
      params ++ params.map { case (key, value) => s"query.${key}" -> value }
    }.getOrElse(Map.empty)

  private def _form_page_view_context_values(
    req: org.http4s.Request[IO],
    app: String,
    service: String,
    operation: String,
    values: Map[String, String]
  ): Map[String, String] = {
    val page = _form_result_template_page(service, operation, values)
    val webappname = _form_result_web_app(app, page)
    _page_view_context(Some(req), webappname, page).values
  }

  private def _page_context_from_providers(
    req: Option[org.http4s.Request[IO]],
    webappname: String,
    page: Vector[String],
    sessionid: Option[String],
    authenticated: Boolean,
    executioncontext: Option[ExecutionContext] = None,
    execution: Option[WebExecutionProjection] = None
  ): WebPageContext =
    req.flatMap { r =>
      executioncontext.orElse(_request_execution_context(r).toOption).map { ctx =>
        given ExecutionContext = ctx
        WebPageContextProviderRuntime.resolve(
          engine.runtimeSubsystem,
          WebPageContextRequest(
            app = webappname,
            page = page,
            routePath = "/web/" + (webappname +: page).mkString("/"),
            values = _query_values(r),
            sessionId = sessionid,
            authenticated = authenticated,
            execution = execution
          )
        )
      }
    }.getOrElse(WebPageContext.empty)

  private def _application_job_badge_counts(
    req: org.http4s.Request[IO],
    app: String
  ): Option[Http4sHttpServer.JobBadgeCounts] =
    _session_id_(req).flatMap { sessionid =>
      _request_execution_context(req).toOption.map { ctx =>
        given ExecutionContext = ctx
        val seenat = _application_job_seen_at.get((sessionid, NamingConventions.toNormalizedSegment(app)))
        val jobs = _visible_application_jobs(app)
        val active = jobs.count(_is_active_application_job)
        val unconfirmed = jobs.count(job => _is_terminal_application_job(job) && seenat.forall(job.updatedAt.isAfter))
        Http4sHttpServer.JobBadgeCounts(active, unconfirmed)
      }
    }

  private def _visible_application_jobs(
    app: String
  )(using ExecutionContext): Vector[JobQueryReadModel] =
    engine.runtimeSubsystem.jobEngine
      .listJobs(limit = Int.MaxValue, persistentOnly = false)
      .filter(_job_belongs_to_app(_, app))
      .flatMap(model => engine.runtimeSubsystem.jobEngine.queryVisible(model.jobId).toOption.flatten)

  private def _is_active_application_job(
    model: JobQueryReadModel
  ): Boolean =
    model.status match {
      case JobStatus.Submitted | JobStatus.Running | JobStatus.Suspended => true
      case _ => false
    }

  private def _is_terminal_application_job(
    model: JobQueryReadModel
  ): Boolean =
    model.status match {
      case JobStatus.Succeeded | JobStatus.Failed | JobStatus.Cancelled => true
      case _ => false
    }

  private def _compose_subsystem_article(
    webappname: String,
    page: Vector[String]
  ): Boolean =
    engine.webDescriptor.appComposition(webappname).isArticle &&
      engine.webDescriptor.staticPageMode(webappname, page) == WebDescriptor.PageMode.Article &&
      _subsystem_shell_available(webappname)

  private def _subsystem_shell_available(
    webappname: String
  ): Boolean =
    engine.webDescriptor.shellComponentName.nonEmpty ||
      _subsystem_shell_layout_available(webappname)

  private def _subsystem_shell_layout_available(
    webappname: String
  ): Boolean = {
    val shellappname = engine.webDescriptor.shellAppName.getOrElse(webappname)
    val layoutnames = (engine.webDescriptor.shellLayoutName.toVector :+ "default").distinct
    _subsystem_shell_web_roots().exists { root =>
      layoutnames.exists { name =>
        _web_inf_layout_candidates(shellappname, name).exists(root.readText(_).isDefined)
      }
    }
  }

  private[http] def _web_app_static_html_candidates(
    webappname: String,
    page: Vector[String],
    componentname: Option[String] = None
  ): Vector[Path] = {
    val webapppath = org.goldenport.cncf.naming.NamingConventions.toNormalizedSegment(webappname)
    if (page.isEmpty)
      _flat_or_app_named_candidates(webappname, Vector(
        Paths.get("index.html"),
        Paths.get(webapppath, "index.html")
      ), componentname)
    else {
      val normalized = page.map(_normalize_web_page_segment)
      val exact =
        if (normalized.last.endsWith(".html"))
          _flat_or_app_named_candidates(webappname, Vector(
            _relative_path(normalized),
            _relative_path(webapppath +: normalized)
          ), componentname)
        else
          Vector.empty
      val html =
        if (normalized.last.endsWith(".html"))
          Vector.empty
        else {
          val withhtml = normalized.init :+ s"${normalized.last}.html"
          _flat_or_app_named_candidates(webappname, Vector(
            _relative_path(withhtml),
            _relative_path(webapppath +: withhtml)
          ), componentname)
        }
      val index = _flat_or_app_named_candidates(webappname, Vector(
        _relative_path(normalized :+ "index.html"),
        _relative_path(webapppath +: (normalized :+ "index.html"))
      ), componentname)
      exact ++ html ++ index
    }
  }

  private def _compose_web_template(
    webappname: String,
    page: Vector[String],
    content: String,
    explicitlayout: Option[String],
    allowimplicitdefault: Boolean,
    subsystemshel: Boolean = false,
    requirelayout: Boolean = false,
    componentname: Option[String] = None
  ): Consequence[WebTemplateComposition] = {
    val normalizedlayout = explicitlayout.map(_.trim).filter(_.nonEmpty)
    val nolayout = normalizedlayout.exists(_.equalsIgnoreCase("none"))
    val layoutscope =
      if (subsystemshel) WebTemplatePartScope.SubsystemShell else WebTemplatePartScope.Default
    val contentscope =
      if (subsystemshel) WebTemplatePartScope.ComponentContent else WebTemplatePartScope.Default
    val withincludes = _expand_template_partials(webappname, page, content, contentscope, componentname)
    val layoutcandidates = _layout_candidates(normalizedlayout, allowimplicitdefault, subsystemshel)
    if (nolayout || (!requirelayout && _static_form_app_renderer.isHtmlDocumentTemplate(content) && layoutcandidates.isEmpty))
      Consequence.success(WebTemplateComposition(withincludes, appliedlayout = false))
    else
      _validate_shell_owner_if_needed(subsystemshel).flatMap { _ =>
        _compose_with_layout_candidates(
          webappname,
          page,
          withincludes,
          layoutcandidates,
          explicitlayout = normalizedlayout.filterNot(_.equalsIgnoreCase("none")),
          layoutscope,
          componentname,
          requirelayout
        )
      }
  }

  private def _validate_shell_owner_if_needed(
    subsystemshel: Boolean
  ): Consequence[Unit] =
    if (subsystemshel) _validate_explicit_shell_owner() else Consequence.success(())

  private def _layout_candidates(
    normalizedlayout: Option[String],
    allowimplicitdefault: Boolean,
    subsystemshel: Boolean
  ): Vector[String] = {
    val explicit = normalizedlayout.filterNot(_.equalsIgnoreCase("none")).toVector
    val subsystemdefault =
      if (subsystemshel)
        engine.webDescriptor.shellLayoutName.toVector
      else
        Vector.empty
    val default =
      if (allowimplicitdefault && (subsystemshel || explicit.isEmpty))
        Vector("default")
      else
        Vector.empty
    (explicit ++ subsystemdefault ++ default).distinct
  }

  private def _compose_with_layout_candidates(
    webappname: String,
    page: Vector[String],
    content: String,
    candidates: Vector[String],
    explicitlayout: Option[String],
    scope: WebTemplatePartScope,
    componentname: Option[String],
    requirelayout: Boolean
  ): Consequence[WebTemplateComposition] =
    candidates match {
      case Vector() =>
        Consequence.success(WebTemplateComposition(content, appliedlayout = false))
      case names =>
        val found = names.view.flatMap { name =>
          _layout_content(webappname, name, scope, componentname).map(name -> _)
        }.headOption
        found match {
          case Some((name, layout)) =>
            _apply_layout(webappname, page, name, layout, content, scope, componentname)
              .map(WebTemplateComposition(_, appliedlayout = true))
          case None =>
            explicitlayout match {
              case Some(name) if !scope.equals(WebTemplatePartScope.SubsystemShell) =>
                Consequence.resourceInvalid(
                  s"Static Form layout not found: ${name}",
                  Cause.Kind.Inconsistency,
                  Seq(
                    Descriptor.Facet.Name(name),
                    Descriptor.Facet.State("static-form-layout-not-found")
                  )
                )
              case _ if requirelayout =>
                val name = names.headOption.getOrElse("default")
                Consequence.resourceInvalid(
                  s"Static Form subsystem shell layout not found: ${name}",
                  Cause.Kind.Inconsistency,
                  Seq(
                    Descriptor.Facet.Name(name),
                    Descriptor.Facet.State("subsystem-shell-layout-not-found")
                  )
                )
              case _ =>
                Consequence.success(WebTemplateComposition(content, appliedlayout = false))
            }
        }
    }

  private def _apply_layout(
    webappname: String,
    page: Vector[String],
    layoutname: String,
    layout: String,
    content: String,
    scope: WebTemplatePartScope,
    componentname: Option[String] = None
  ): Consequence[String] =
    if (!layout.contains("${content}"))
      Consequence.resourceInvalid(
        s"Static Form layout lacks $${content} slot: ${layoutname}",
        Cause.Kind.Inconsistency,
        Seq(
          Descriptor.Facet.Name(layoutname),
          Descriptor.Facet.Expected("${content}"),
          Descriptor.Facet.State("static-form-layout-missing-content-slot")
        )
      )
    else {
      val withcontent = layout.replace("${content}", content)
      Consequence.success(_expand_template_partials(webappname, page, withcontent, scope, componentname))
    }

  private def _expand_template_partials(
    webappname: String,
    page: Vector[String],
    template: String,
    scope: WebTemplatePartScope = WebTemplatePartScope.Default,
    componentname: Option[String] = None
  ): String = {
    @annotation.tailrec
    def _loop_(value: String, remaining: Int): String =
      if (remaining <= 0)
        value
      else {
        val next = _expand_textus_includes(webappname, page, _expand_textus_widgets(webappname, page, _expand_partial_placeholders(webappname, page, value, scope, componentname), scope, componentname), scope, componentname)
        if (next == value) next else _loop_(next, remaining - 1)
      }
    _loop_(template, 8)
  }

  private def _expand_partial_placeholders(
    webappname: String,
    page: Vector[String],
    template: String,
    scope: WebTemplatePartScope,
    componentname: Option[String] = None
  ): String =
    """\$\{partial\.([A-Za-z0-9_.-]+)\}""".r.replaceAllIn(template, m =>
      java.util.regex.Matcher.quoteReplacement(_partial_content(webappname, page, m.group(1), scope, componentname).getOrElse(""))
    )

  private def _expand_textus_includes(
    webappname: String,
    page: Vector[String],
    template: String,
    scope: WebTemplatePartScope,
    componentname: Option[String] = None
  ): String = {
    val include = """<textus(?::include|-include)\b([^>]*)></textus(?::include|-include)>""".r
    include.replaceAllIn(template, m => {
      val attrs = _template_attrs(m.group(1))
      java.util.regex.Matcher.quoteReplacement(
        attrs.get("name").flatMap(_partial_content(webappname, page, _, scope, componentname)).getOrElse("")
      )
    })
  }

  private def _expand_textus_widgets(
    webappname: String,
    page: Vector[String],
    template: String,
    scope: WebTemplatePartScope,
    componentname: Option[String] = None
  ): String = {
    val widget = """<textus(?::widget|-widget)\b([^>]*)></textus(?::widget|-widget)>""".r
    widget.replaceAllIn(template, m => {
      val attrs = _template_attrs(m.group(1))
      val content = attrs.get("name").flatMap(_widget_content(webappname, page, _, scope, componentname)).getOrElse("")
      java.util.regex.Matcher.quoteReplacement(_apply_widget_attrs(content, attrs))
    })
  }

  private def _apply_widget_attrs(
    template: String,
    attrs: Map[String, String]
  ): String =
    """\$\{widget\.([A-Za-z0-9_.:-]+)\}""".r.replaceAllIn(template, m =>
      java.util.regex.Matcher.quoteReplacement(attrs.getOrElse(m.group(1), ""))
    )

  private def _has_textus_include(template: String): Boolean =
    """<textus(?:(?::include|-include)|(?::widget|-widget))\b""".r.findFirstIn(template).nonEmpty

  private def _has_property_placeholder(template: String): Boolean =
    """\$\{[A-Za-z0-9_.-]+\}""".r.findFirstIn(template).nonEmpty

  private def _layout_content(
    webappname: String,
    name: String,
    scope: WebTemplatePartScope = WebTemplatePartScope.Default,
    componentname: Option[String] = None
  ): Option[String] =
    if (!_safe_template_part_name(name))
      None
    else
      _web_resource_roots(scope, componentname).view.flatMap { root =>
        _web_inf_layout_candidates(_template_part_app_name(webappname, scope), name, componentname).view.flatMap(root.readText)
      }.headOption

  private def _partial_content(
    webappname: String,
    page: Vector[String],
    name: String,
    scope: WebTemplatePartScope = WebTemplatePartScope.Default,
    componentname: Option[String] = None
  ): Option[String] =
    if (!_safe_template_part_name(name))
      None
    else
      _web_resource_roots(scope, componentname).view.flatMap { root =>
        _web_inf_partial_candidates(_template_part_app_name(webappname, scope), page, name, scope, componentname).view.flatMap(root.readText)
      }.headOption

  private def _widget_content(
    webappname: String,
    page: Vector[String],
    name: String,
    scope: WebTemplatePartScope = WebTemplatePartScope.Default,
    componentname: Option[String] = None
  ): Option[String] =
    if (!_safe_template_part_name(name))
      None
    else
      _web_resource_roots(scope, componentname).view.flatMap { root =>
        _web_inf_widget_candidates(_template_part_app_name(webappname, scope), page, name, scope, componentname).view.flatMap(root.readText)
      }.headOption

  private def _template_part_app_name(
    webappname: String,
    scope: WebTemplatePartScope
  ): String =
    scope match {
      case WebTemplatePartScope.SubsystemShell =>
        engine.webDescriptor.shellAppName.getOrElse(webappname)
      case _ =>
        webappname
    }

  private def _web_inf_layout_candidates(
    webappname: String,
    name: String,
    componentname: Option[String] = None
  ): Vector[Path] = {
    val webapppath = org.goldenport.cncf.naming.NamingConventions.toNormalizedSegment(webappname)
    _flat_or_app_named_candidates(webappname, Vector(
      Paths.get("WEB-INF", "layouts", s"${name}.html"),
      Paths.get(webapppath, "WEB-INF", "layouts", s"${name}.html")
    ), componentname)
  }

  private def _web_inf_partial_candidates(
    webappname: String,
    page: Vector[String],
    name: String,
    scope: WebTemplatePartScope,
    componentname: Option[String] = None
  ): Vector[Path] = {
    val webapppath = org.goldenport.cncf.naming.NamingConventions.toNormalizedSegment(webappname)
    val localpage = _web_inf_page_path(page)
    val localflat = localpage.toVector.map { pagePath =>
      _relative_path(Vector("WEB-INF", "partials") ++ pagePath :+ s"${name}.html")
    }
    val localapp = localpage.toVector.map { pagePath =>
      _relative_path(webapppath +: (Vector("WEB-INF", "partials") ++ pagePath :+ s"${name}.html"))
    }
    val globalflat = Vector(Paths.get("WEB-INF", "partials", s"${name}.html"))
    val globalapp = Vector(Paths.get(webapppath, "WEB-INF", "partials", s"${name}.html"))
    scope match {
      case WebTemplatePartScope.ComponentContent =>
        localapp ++ localflat ++ globalapp ++ globalflat
      case _ =>
        if (_is_flat_web_root_app(webappname, componentname))
          localflat ++ localapp ++ globalflat ++ globalapp
        else
          localapp ++ localflat ++ globalapp ++ globalflat
    }
  }

  private def _web_inf_widget_candidates(
    webappname: String,
    page: Vector[String],
    name: String,
    scope: WebTemplatePartScope,
    componentname: Option[String] = None
  ): Vector[Path] = {
    val webapppath = org.goldenport.cncf.naming.NamingConventions.toNormalizedSegment(webappname)
    val localpage = _web_inf_page_path(page)
    val localflat = localpage.toVector.map { pagePath =>
      _relative_path(Vector("WEB-INF", "widgets") ++ pagePath :+ s"${name}.html")
    }
    val localapp = localpage.toVector.map { pagePath =>
      _relative_path(webapppath +: (Vector("WEB-INF", "widgets") ++ pagePath :+ s"${name}.html"))
    }
    val globalflat = Vector(Paths.get("WEB-INF", "widgets", s"${name}.html"))
    val globalapp = Vector(Paths.get(webapppath, "WEB-INF", "widgets", s"${name}.html"))
    scope match {
      case WebTemplatePartScope.ComponentContent =>
        localapp ++ localflat ++ globalapp ++ globalflat
      case _ =>
        if (_is_flat_web_root_app(webappname, componentname))
          localflat ++ localapp ++ globalflat ++ globalapp
        else
          localapp ++ localflat ++ globalapp ++ globalflat
    }
  }

  private def _web_inf_page_path(
    page: Vector[String]
  ): Option[Vector[String]] = {
    val normalized =
      if (page.isEmpty) Vector("index")
      else page.map(_normalize_web_page_segment).map(_.stripSuffix(".html"))
    Option.when(normalized.nonEmpty && normalized.forall(_safe_template_part_name))(normalized)
  }

  private def _static_page_layout(
    webappname: String,
    page: Vector[String]
  ): Option[String] =
    engine.webDescriptor.staticPageCustomization(webappname, page).flatMap(_.layout)
      .orElse(engine.webDescriptor.appLayout(webappname))

  private def _form_layout(
    app: String,
    service: String,
    operation: String
  ): Option[String] =
    _form_descriptor(app, service, operation).flatMap(_.layout)
      .orElse(engine.webDescriptor.appLayout(app))

  private def _web_app_asset_completion(
    webappname: String
  ): StaticFormAppLayout.AssetCompletionOptions = {
    val assets = engine.webDescriptor.assets.merge(engine.webDescriptor.appAssets(webappname))
    StaticFormAppLayout.AssetCompletionOptions(
      declaredCss = assets.css,
      declaredJs = assets.js,
      favicon = assets.favicon
    )
  }

  private def _safe_template_part_name(
    value: String
  ): Boolean =
    value.nonEmpty && value.forall { c =>
      c.isLetterOrDigit || c == '-' || c == '_' || c == '.'
    }

  private def _template_attrs(
    text: String
  ): Map[String, String] = {
    val attr = """([A-Za-z0-9_.:-]+)\s*=\s*"([^"]*)"""".r
    attr.findAllMatchIn(text).map(m => m.group(1) -> m.group(2)).toMap
  }

  private def _flat_or_app_named_candidates(
    webappname: String,
    flatfirst: Vector[Path],
    componentname: Option[String] = None
  ): Vector[Path] =
    if (_is_flat_web_root_app(webappname, componentname)) flatfirst else flatfirst.reverse

  private def _is_flat_web_root_app(
    webappname: String
  ): Boolean =
    _is_flat_web_root_app(webappname, None)

  private def _is_flat_web_root_app(
    webappname: String,
    componentname: Option[String]
  ): Boolean = {
    val normalized = org.goldenport.cncf.naming.NamingConventions.toNormalizedSegment(webappname)
    val staticapps = engine.webDescriptor.apps.filter(app => app.effectiveKind.equalsIgnoreCase("static-form"))
    (staticapps.size == 1 && staticapps.head.normalizedName == normalized) ||
      componentname.exists { component =>
        engine.webDescriptor.routeAppsForComponent(component) == Vector(normalized)
      }
  }

  private def _normalize_web_page_segment(
    segment: String
  ): String =
    if (segment.endsWith(".html"))
      s"${org.goldenport.cncf.naming.NamingConventions.toNormalizedSegment(segment.stripSuffix(".html"))}.html"
    else
      org.goldenport.cncf.naming.NamingConventions.toNormalizedSegment(segment)

  private def _safe_web_page_path(
    page: Vector[String]
  ): Boolean =
    page.forall { segment =>
      segment.nonEmpty &&
        !segment.contains("..") &&
        !segment.contains("/") &&
        !segment.contains("\\") &&
        org.goldenport.cncf.naming.NamingConventions.toNormalizedSegment(segment) != "web-inf"
    }

  private def _safe_document_path(
    page: Vector[String]
  ): Boolean =
    page.nonEmpty && page.forall { segment =>
      segment.nonEmpty &&
        !segment.contains("..") &&
        !segment.contains("/") &&
        !segment.contains("\\") &&
        org.goldenport.cncf.naming.NamingConventions.toNormalizedSegment(segment) != "web-inf"
    }

  private def _component_exists(
    componentname: String
  ): Boolean =
    _presentation_component(componentname).isDefined

  // A browser route may carry shortid as its locator.  Convert it at the HTTP
  // boundary, before the Admin operation receives an EntityId input.
  private def _component_entity_route_canonical_id(
    app: String,
    entity: String,
    routeid: String
  ): Option[String] =
    val collectionoption = _presentation_component(app).
      flatMap(_.entitySpace.entityOption[Any](entity))
    EntityId.parse(routeid) match {
      case Consequence.Success(id) =>
        collectionoption.
          filter(_.descriptor.collectionId == id.collection).
          map(_ => id.value).
          filter(_.nonEmpty)
      case Consequence.Failure(_) => None
    }

  private def _safe_asset_name(
    assetname: String
  ): Boolean =
    assetname.nonEmpty && !assetname.contains("..") && !assetname.contains("/") && !assetname.contains("\\")

  private def _safe_asset_path(
    assetpath: Vector[String]
  ): Boolean =
    assetpath.nonEmpty && assetpath.forall(_safe_asset_name)

  private def _relative_path(
    segments: Vector[String]
  ): Path =
    Paths.get(segments.mkString("/"))

  private def _web_path_segments(
    req: org.http4s.Request[IO]
  ): Vector[String] =
    req.uri.path.renderString.split("/").toVector.filter(_.nonEmpty)

  private def _web_global_asset_path(
    req: org.http4s.Request[IO]
  ): Option[Vector[String]] =
    _web_path_segments(req) match {
      case Vector("web", "assets", tail*) =>
        Some(tail.toVector)
      case _ =>
        None
    }

  private def _web_component_asset_path(
    req: org.http4s.Request[IO]
  ): Option[(String, String, Vector[String])] =
    _web_path_segments(req) match {
      case Vector("web", component, webApp, "assets", tail*) =>
        Some((component, webApp, tail.toVector))
      case _ =>
        None
    }

  private def _web_component_route_asset_path(
    req: org.http4s.Request[IO]
  ): Option[(String, String, Vector[String])] =
    _web_path_segments(req) match {
      case Vector("web", component, tail*) if tail.nonEmpty =>
        val segments = tail.toVector
        segments.indexOf("assets") match {
          case index if index >= 0 =>
            val routepath = Vector("web", component) ++ segments.take(index)
            val assetpath = segments.drop(index + 1)
            _component_web_app_route(component, routepath).collect {
              case route if route.remainingPath.isEmpty =>
                (
                  route.target.normalizedComponent,
                  route.target.normalizedApp,
                  assetpath
                )
            }
          case _ =>
            None
        }
      case _ =>
        None
    }

  private def _web_component_app_route_path(
    req: org.http4s.Request[IO]
  ): Option[(String, String, Vector[String])] =
    _web_path_segments(req) match {
      case Vector("web", component, tail*) if tail.nonEmpty =>
        _component_web_app_route(component, Vector("web", component) ++ tail.toVector).map { route =>
          (route.target.normalizedComponent, route.target.normalizedApp, route.remainingPath)
        }
      case _ =>
        None
    }

  private def _component_web_app_route(
    component: String,
    path: Vector[String]
  ): Option[WebDescriptor.ResolvedRoute] =
    engine.webDescriptor.webAppRouteFor(component, path)

  private def _web_alias_asset_path(
    req: org.http4s.Request[IO]
  ): Option[(String, Vector[String])] =
    _web_path_segments(req) match {
      case Vector("web", app, "assets", tail*) =>
        Some((app, tail.toVector))
      case _ =>
        None
    }

  private def _asset_response(
    content: BinaryBag,
    mediatype: MediaType
  ): IO[HResponse[IO]] =
    IO.pure(
      HResponse[IO](HStatus.Ok)
        .withEntity(fs2.io.readInputStream(IO(content.openInputStream()), 8192, closeAfterUse = true))
        .withContentType(`Content-Type`(mediatype, None))
    )

  private def _asset_media_type(
    assetname: String
  ): MediaType =
    assetname.toLowerCase(java.util.Locale.ROOT) match {
      case x if x.endsWith(".css") => MediaType.text.css
      case x if x.endsWith(".js") => MediaType.application.javascript
      case x if x.endsWith(".json") => MediaType.application.json
      case x if x.endsWith(".html") => MediaType.text.html
      case x if x.endsWith(".md") || x.endsWith(".markdown") => _media_type("text/markdown")
      case x if x.endsWith(".pdf") => _media_type("application/pdf")
      case x if x.endsWith(".svg") => _media_type("image/svg+xml")
      case x if x.endsWith(".ico") => _media_type("image/x-icon")
      case x if x.endsWith(".png") => _media_type("image/png")
      case x if x.endsWith(".jpg") || x.endsWith(".jpeg") => _media_type("image/jpeg")
      case x if x.endsWith(".woff") => _media_type("font/woff")
      case x if x.endsWith(".woff2") => _media_type("font/woff2")
      case _ => MediaType.text.plain
    }

  private def _media_type(
    value: String
  ): MediaType =
    MediaType.parse(value).fold(_ => MediaType.text.plain, identity)

  private[http] def _web_descriptor_config_root(): Option[WebResourceRoot] =
    engine.webDescriptorConfigurationPathOption
      .getOrElse(RuntimeConfig.getString(engine.runtimeSubsystem.configuration, RuntimeConfig.webDescriptorKey).map(Paths.get(_)))
      .map { path =>
      if (WebResourceRoot.isArchiveFile(path))
        WebResourceRoot.archive(path)
      else if (Files.isDirectory(path))
        WebResourceRoot.directory(path.resolve("web"))
      else
        WebResourceRoot.directory(Option(path.getParent).getOrElse(Paths.get(".")))
    }

  private[http] def _subsystem_descriptor_web_root(): Option[WebResourceRoot] =
    engine.runtimeSubsystem.descriptor.map { d =>
      if (WebResourceRoot.isArchiveFile(d.path))
        WebResourceRoot.archive(d.path)
      else
        WebResourceRoot.directory(d.path.resolve("web"))
    }

  private def _form_descriptor(
    app: String,
    service: String,
    operation: String
  ): Option[WebDescriptor.Form] =
    engine.webDescriptor.form.get(Vector(app, service, operation).mkString("."))

  private def _render_redirect_template(
    template: String,
    app: String,
    service: String,
    operation: String,
    form: Record,
    response: HttpResponse,
    executionmetadata: RuntimeContext.ExecutionMetadata = RuntimeContext.ExecutionMetadata.empty
  ): String = {
    val formvalues = _form_values(form)
    val resultvalues = _result_values(response)
    val resultid = _redirect_result_id(response, formvalues, resultvalues)
    val values =
      formvalues ++ Map(
        "component" -> app,
        "service" -> service,
        "operation" -> operation,
        "result.status" -> response.code.toString,
        "result.body" -> response.getString.getOrElse("")
      ) ++ resultvalues ++
        resultid.map("result.id" -> _).toMap ++
        FormResultMetadata.executionTemplateValues(executionmetadata)
    """\$\{([A-Za-z0-9_.-]+)\}""".r.replaceAllIn(template, m =>
      java.util.regex.Matcher.quoteReplacement(PropertyValueResolver.value(values, m.group(1)).getOrElse(""))
    )
  }

  private def _redirect_result_id(
    response: HttpResponse,
    formvalues: Map[String, String],
    resultvalues: Map[String, String]
  ): Option[String] =
    resultvalues.get("result.id") match {
      case Some(id) if _response_body_is_json(response) =>
        Some(id)
      case Some(id) =>
        Some(_normalize_redirect_result_id(id))
      case None =>
        formvalues.get("id")
    }

  private def _normalize_redirect_result_id(id: String): String = {
    val firstline = id.linesIterator.take(1).toVector.headOption.getOrElse(id).trim
    firstline.split(":", 2).toList match {
      case _ :: suffix :: Nil => suffix.trim
      case _ => firstline
    }
  }

  private def _response_body_is_json(response: HttpResponse): Boolean =
    response.getString.exists(body => io.circe.parser.parse(body).toOption.exists(_.isObject))

  private def _error_values(response: HttpResponse): Map[String, String] =
    Map(
      "error.status" -> response.code.toString,
      "error.body" -> response.getString.getOrElse("")
    )

  private def _error_values(
    response: HttpResponse,
    metadata: RuntimeContext.ExecutionMetadata
  ): Map[String, String] =
    _error_values(response) ++
      FormResultMetadata.executionTemplateValues(metadata).map { case (key, value) =>
        s"error.diagnostic.${key.stripPrefix("result.execution.")}" -> value
      }

  private def _result_values(response: HttpResponse): Map[String, String] = {
    FormResultMetadata.fromHttpResponse(response).toTemplateValues
  }

  private def _render_admin_redirect_template(
    template: String,
    app: String,
    surface: String,
    collection: String,
    operation: String,
    form: Record,
    result: AdminFormDispatchResult
  ): String = {
    val id = form.getString("id")
    val resultid = id.orElse(FormResultMetadata.fromHttpResponse(result.response).id)
    val values =
      _form_values(form) ++ Map(
        "component" -> app,
        "surface" -> surface,
        "collection" -> collection,
        "service" -> s"admin.${surface}.${collection}",
        "operation" -> operation,
        "result.status" -> result.response.code.toString,
        "result.body" -> result.message
      ) ++ id.map("id" -> _).toMap ++ resultid.map("result.id" -> _).toMap
    """\$\{([A-Za-z0-9_.-]+)\}""".r.replaceAllIn(template, m =>
      java.util.regex.Matcher.quoteReplacement(PropertyValueResolver.value(values, m.group(1)).getOrElse(""))
    )
  }

  private def _see_other(path: String): HResponse[IO] =
    HResponse[IO](HStatus.SeeOther).putHeaders(Location(Uri.unsafeFromString(path)))

  private def _temporary_redirect(path: String): HResponse[IO] =
    HResponse[IO](HStatus.TemporaryRedirect).putHeaders(Location(Uri.unsafeFromString(path)))

  private def _head_response(response: HResponse[IO]): HResponse[IO] =
    response.withBodyStream(Stream.empty)

  private def _is_head_excluded_request(req: org.http4s.Request[IO]): Boolean =
    req.uri.path.renderString == "/mcp"

  private def _is_root_request(req: org.http4s.Request[IO]): Boolean = {
    val path = req.uri.path.renderString
    path == "/" || path.isEmpty
  }

  private def _is_rest_v1_request(req: org.http4s.Request[IO]): Boolean = {
    val path = req.uri.path.renderString
    path == "/rest/v1" || path == "/rest/v1/" || path.startsWith("/rest/v1/")
  }

  private def _is_job_experience_rest_request(req: org.http4s.Request[IO]): Boolean = {
    val segments = _rest_execution_path(req).split("/").toVector.filter(_.nonEmpty)
    (
      for {
        componentname <- segments.headOption
        servicename <- segments.drop(1).headOption
        component <- _component(componentname)
      } yield
        component.componentId == BuiltinComponentIdentity.JOB_CONTROL &&
          NamingConventions.equivalentByNormalized(servicename, "job_experience") &&
          component.protocol.services.services.exists { definition =>
            NamingConventions.equivalentByNormalized(definition.name, servicename)
          }
    ).getOrElse(false)
  }

  private def _is_rest_compatibility_request(req: org.http4s.Request[IO]): Boolean = {
    val path = req.uri.path.renderString
    (path == "/rest" || path == "/rest/" || path.startsWith("/rest/")) &&
      !_is_rest_v1_request(req)
  }

  private def _rest_execution_path(req: org.http4s.Request[IO]): String = {
    val path = req.uri.path.renderString
    val stripped =
      if (path == "/rest/v1" || path == "/rest/v1/") "/"
      else path.stripPrefix("/rest/v1")
    if (stripped.isEmpty) "/" else stripped
  }

  private[http] def _rest_mutation_request(
    req: org.http4s.Request[IO],
    request: HttpRequest
  ): Consequence[HttpRequest] =
    _rest_mutation_request_with_original_method(req, request, req.method)

  private def _rest_mutation_request_with_original_method(
    req: org.http4s.Request[IO],
    request: HttpRequest,
    originalmethod: Method
  ): Consequence[HttpRequest] =
    engine.runtimeSubsystem._http_operation(request) match {
      case Some(selected: org.goldenport.cncf.display.DisplayMutationHttpOperation) =>
        val expected = selected._expected_http_method match {
          case HttpRequest.GET => Method.GET
          case HttpRequest.POST => Method.POST
          case HttpRequest.PUT => Method.PUT
          case HttpRequest.DELETE => Method.DELETE
          case _ => Method.GET
        }
        if (originalmethod == expected) Consequence.success(request)
        else org.goldenport.cncf.display.DisplayMutation.inputInvalidC("VALUE_INVALID", "request.method")
      case _ => _ordinary_rest_mutation_request(req, request)
    }

  private def _ordinary_rest_mutation_request(
    req: org.http4s.Request[IO],
    request: HttpRequest
  ): Consequence[HttpRequest] =
    if (
      req.method != Method.PUT ||
      !_is_entity_revision_rest_request(req)
    )
      Consequence.success(request)
    else
      _header_value(req, EntityRevisionTransport.ifMatchHeaderName) match {
        case Some(value) =>
          EntityRevisionTransport.parseEntityTagC(value).map { revision =>
            SecurityAuthenticationProvenance.inheritCredentialTransports(request, request.copy(
              header = request.header
                .upsertSingle(
                  EntityMutationAdapterDefaults.profilePropertyName,
                  EntityMutationAdapterDefaults.strictRestProfile
                )
                .upsertSingle(
                  EntityRevisionTransport.observedRevisionPropertyName,
                  revision.value
                )
            ))
          }
        case None =>
          Consequence.success(
            SecurityAuthenticationProvenance.inheritCredentialTransports(request, request.copy(
              header = request.header.upsertSingle(
                EntityMutationAdapterDefaults.profilePropertyName,
                EntityMutationAdapterDefaults.idempotentRestProfile
              )
            ))
          )
      }

  private def _rest_latest_stable_target(req: org.http4s.Request[IO]): String = {
    val path = req.uri.path.renderString
    val redirectedpath =
      if (path == "/rest" || path == "/rest/") "/rest/v1"
      else s"/rest/v1${path.stripPrefix("/rest")}"
    _redirect_target_with_query(req, redirectedpath)
  }

  private def _redirect_target_with_query(
    req: org.http4s.Request[IO],
    path: String
  ): String = {
    val query = req.uri.query.renderString
    if (query.nonEmpty) s"$path?$query" else path
  }

  private[http] def _login_page(
    req: org.http4s.Request[IO],
    app: String,
    error: Option[String] = None
  ): IO[HResponse[IO]] = {
    val returnto = _login_return_to(_query_values(req)).getOrElse(s"/web/${_escape_path_segment(app)}")
    val hiddenreturnto =
      s"""<input type="hidden" name="returnTo" value="${_escape_html(returnto)}">"""
    _html(
      StaticFormAppRenderer.Page(
        s"""<!doctype html>
           |<html lang="en">
           |<head>
           |  <meta charset="utf-8">
           |  <meta name="viewport" content="width=device-width, initial-scale=1">
           |  <title>${_escape_html(app)} Login</title>
           |  <link href="/web/assets/bootstrap.min.css" rel="stylesheet">
           |</head>
           |<body class="bg-light">
           |  <main class="container py-5">
           |    <div class="row justify-content-center">
           |      <div class="col-12 col-md-6 col-lg-4">
           |        <div class="card shadow-sm">
           |          <div class="card-body">
           |            <h1 class="h4 mb-3">${_escape_html(app)} Login</h1>
           |            ${error.map(e => s"""<div class="alert alert-danger" role="alert">${_escape_html(e)}</div>""").getOrElse("")}
           |            <form method="post" action="/web/${_escape_path_segment(app)}/login">
           |              $hiddenreturnto
           |              <div class="mb-3">
           |                <label class="form-label" for="username">Username</label>
           |                <input class="form-control" id="username" name="username" autocomplete="username" required>
           |              </div>
           |              <div class="mb-3">
           |                <label class="form-label" for="password">Password</label>
           |                <input class="form-control" id="password" name="password" type="password" autocomplete="current-password" required>
           |              </div>
           |              <button class="btn btn-primary w-100" type="submit">Login</button>
           |            </form>
           |          </div>
           |        </div>
           |      </div>
           |    </div>
           |  </main>
           |</body>
           |</html>""".stripMargin
      )
    )
  }

  private[http] def _login_submit(
    req: org.http4s.Request[IO],
    app: String
  ): IO[HResponse[IO]] =
    _auth_service match {
      case Some(service) =>
        for {
          form <- _to_plain_form_record(req)
          response <- {
            given ExecutionContext = ExecutionContext.create()
            val formattributes = form.asMap.map((k, v) => k -> v.toString)
            service.login(AuthenticationRequest(_request_attributes(req, formattributes))) match {
              case org.goldenport.Consequence.Success(summary) =>
                val sessionid = summary.sessionId.getOrElse(throw new IllegalStateException("auth.login must return session id"))
                IO.pure(
                  _see_other(_login_return_to(_query_values(req) ++ formattributes).getOrElse(s"/web/${app}"))
                    .addCookie(_session_cookie(sessionid))
                )
              case org.goldenport.Consequence.Failure(c) =>
                if (_has_exact_web_route_alias(Vector("web", app, "login")))
                  IO.pure(_see_other(_login_error_redirect(app, c.displayMessage, _login_return_to(_query_values(req) ++ formattributes))))
                else
                  _login_page(req, app, Some(c.displayMessage))
            }
          }
        } yield response
      case None =>
        _web_error_response(Some(app), HStatus.ServiceUnavailable, "Authentication service is unavailable.", s"/web/${app}/login")
    }

  private[http] def _logout_submit(
    req: org.http4s.Request[IO],
    app: String
  ): IO[HResponse[IO]] =
    _auth_service match {
      case Some(service) =>
        given ExecutionContext = ExecutionContext.create()
        service.logout(AuthenticationRequest(_request_attributes(req))) match {
          case org.goldenport.Consequence.Success(_) =>
            IO.pure(
              _see_other(s"/web/${app}/login")
                .addCookie(_expired_session_cookie)
            )
          case org.goldenport.Consequence.Failure(c) =>
            _web_error_response(Some(app), c, s"/web/${app}/logout", req.method.name)
        }
      case None =>
        IO.pure(
          _see_other(s"/web/${app}/login")
            .addCookie(_expired_session_cookie)
        )
    }

  private[http] def _current_session(
    req: org.http4s.Request[IO],
    app: String
  ): IO[HResponse[IO]] =
    _auth_service match {
      case Some(service) =>
        given ExecutionContext = ExecutionContext.create()
        val authrequest =
          _session_id_(req)
            .map(_session_authentication_request)
            .getOrElse(AuthenticationRequest(_request_attributes(req)))
        service.currentSession(authrequest) match {
          case org.goldenport.Consequence.Success(summary) =>
            _json(StaticFormAppRenderer.Page(summary.toJson.noSpaces))
          case org.goldenport.Consequence.Failure(c) =>
            _web_error_response(Some(app), c, s"/web/${app}/session", req.method.name)
        }
      case None =>
        _web_error_response(Some(app), HStatus.ServiceUnavailable, "Authentication service is unavailable.", s"/web/${app}/session")
    }

  private def _auth_service: Option[AuthComponent.AuthService] =
    engine.runtimeSubsystem
      .findComponent(org.goldenport.cncf.component.builtin.BuiltinComponentIdentity.AUTH)
      .flatMap(_.port.get[AuthComponent.AuthService])

  private def _request_attributes(
    req: org.http4s.Request[IO],
    extra: Map[String, String] = Map.empty
  ): Map[String, String] =
    _request_header_record(req).asMap.view.mapValues(_.toString).toMap ++
      _query_values(req) ++
      extra

  private def _has_exact_web_route_alias(
    path: Vector[String]
  ): Boolean =
    engine.webDescriptor.webRouteFor(path).isDefined

  private def _login_error_redirect(
    app: String,
    error: String,
    returnto: Option[String]
  ): String = {
    val base = Uri.unsafeFromString(s"/web/${_escape_path_segment(app)}/login")
      .withQueryParam("error", error)
    returnto.fold(base)(x => base.withQueryParam("returnTo", x)).renderString
  }

  private def _login_return_to(
    params: Map[String, String]
  ): Option[String] =
    params.get("returnTo")
      .map(_.trim)
      .filter(_non_empty_local_web_path)

  private def _non_empty_local_web_path(
    path: String
  ): Boolean =
    path.nonEmpty &&
      path.startsWith("/") &&
      !path.startsWith("//")
    && !path.contains("\r")
    && !path.contains("\n")

  private[http] def _request_header_record(
    req: org.http4s.Request[IO],
    query: Record = Record.empty,
    form: Record = Record.empty
  ): Record = {
    val base = req.headers.headers
      .filterNot(h => _is_raw_session_header(h.name.toString) || ConclusionDisclosure.isCookieMetadata(h.name.toString))
      .map(h => h.name.toString -> h.value).toVector
    val enriched =
      _session_id_(req, query, form) match {
        case Some(sessionid) =>
          base :+ ("x-textus-session" -> sessionid)
        case _ =>
          base
      }
    Record.create(enriched)
  }

  private def _disclosure_header_record(req: org.http4s.Request[IO]): Record =
    ConclusionDisclosure.withCookieCredentials(_request_header_record(req),
      req.headers.headers.filter(_.name.toString.equalsIgnoreCase("Cookie")).map(_.value).toVector)

  private def _is_raw_session_header(name: String): Boolean =
    val lower = name.trim.toLowerCase(java.util.Locale.ROOT)
    lower == "cookie" || lower == "set-cookie" || lower == "x-textus-session"

  private def _request_execution_context(
    req: org.http4s.Request[IO],
    componentname: Option[String] = None
  ): Consequence[ExecutionContext] =
    _request_execution_context(req, componentname, Set.empty)

  /** A matched browser flow is completion authority only, never ingress authentication. */
  private def _oauth_callback_context(
    component: org.goldenport.cncf.component.Component
  ): Consequence[ExecutionContext] =
    WebExecutionResolutionPolicy.resolveForRuntimeSubsystem(engine.runtimeSubsystem).flatMap { _ =>
      engine.runtimeSubsystem.executionProfileC.map { _ =>
        ExecutionContext.withSecurityContext(component.logic.executionContext(), SecurityContext(
          Http4sHttpServer.OAuthCallbackPrincipal,
          Set.empty,
          SecurityLevel("anonymous"),
          SubjectKind.Anonymous,
          None
        ))
      }
    }

  private def _static_request_execution_context(
    req: org.http4s.Request[IO],
    componentname: Option[String]
  ): Consequence[WebRequestExecution] =
    _request_execution(
      req,
      componentname,
      Set("locale", "user.locale", "textus.locale")
    )

  private def _request_execution_context(
    req: org.http4s.Request[IO],
    componentname: Option[String],
    excludedattributekeys: Set[String]
  ): Consequence[ExecutionContext] =
    _request_execution(req, componentname, excludedattributekeys).map(_.executioncontext)

  private def _request_execution(
    req: org.http4s.Request[IO],
    componentname: Option[String],
    excludedattributekeys: Set[String]
  ): Consequence[WebRequestExecution] = {
    val excluded = excludedattributekeys.map(
      _.trim.toLowerCase(java.util.Locale.ROOT).replace("_", "").replace("-", "")
    )
    val attributes = _request_header_record(req).asMap.iterator
      .filterNot { case (key, _) =>
        excluded.contains(key.trim.toLowerCase(java.util.Locale.ROOT).replace("_", "").replace("-", ""))
      }
      .map { case (key, value) =>
        key -> Option(value).map(_.toString).getOrElse("")
      }
      .toMap
    val base = componentname.flatMap(_component).map(_.logic.executionContext()).getOrElse(ExecutionContext.create())
    WebExecutionResolutionPolicy
      .resolveForRuntimeSubsystem(engine.runtimeSubsystem)
      .flatMap { resolution =>
        engine.runtimeSubsystem.executionProfileC.flatMap { subsystemprofile =>
          IngressSecurityResolver
            .resolve(subsystemprofile, base, attributes)
            .map { resolved =>
              SecurityAuthenticationProvenance.withCredentialTransports(
                resolved.executionContext.security, _credential_transports(req))
              WebRequestExecution(resolved.executionContext, resolution)
            }
        }
      }
  }

  private def _request_header_value(
    req: org.http4s.Request[IO],
    name: String
  ): Option[String] =
    req.headers.headers.iterator
      .find(_.name.toString.equalsIgnoreCase(name))
      .map(_.value)
      .map(_.trim)
      .filter(_.nonEmpty)

  private def _development_form_header_record(
    req: org.http4s.Request[IO],
    query: Record = Record.empty,
    form: Record = Record.empty
  ): Record = {
    val base = _request_header_record(req, query, form)
    if (!_is_development_operation_mode(_operation_mode))
      base
    else {
      val pairs = _with_header_if_absent(
        _with_header_if_absent(base.asMap.toVector, "x-textus-debug-calltree", "true"),
        "x-textus-debug-save-calltree",
        "true"
      )
      Record.create(pairs)
    }
  }

  private def _with_header_if_absent(
    pairs: Vector[(String, Any)],
    key: String,
    value: String
  ): Vector[(String, Any)] =
    if (pairs.exists { case (k, _) => k.equalsIgnoreCase(key) })
      pairs
    else
      pairs :+ (key -> value)

  private def _is_development_operation_mode(
    mode: OperationMode
  ): Boolean =
    mode == OperationMode.Develop || mode == OperationMode.Test

  private[http] def _session_id_(
    req: org.http4s.Request[IO],
    query: Record = Record.empty,
    form: Record = Record.empty
  ): Option[String] = {
    val candidates =
      req.headers.headers
        .collectFirst {
          case h if h.name.toString.equalsIgnoreCase("x-textus-session") => h.value
        }
        .toVector ++
        _session_cookie_names(req).flatMap { name =>
          req.cookies.collectFirst {
            case cookie if cookie.name.equalsIgnoreCase(name) => cookie.content
          }.toVector
        } ++
        form.getString("x-textus-session").toVector ++
        query.getString("x-textus-session").toVector
    candidates.iterator.map(_.trim).flatMap(_valid_session_id).nextOption()
  }

  private def _valid_session_id(value: String): Option[String] =
    SessionId.option(value).map(_.value)

  private def _web_csrf_context(
    req: org.http4s.Request[IO]
  ): WebCsrfContext = {
    val sessionid = _session_id_(req)
    val existing = _request_csrf_cookie(req)
      .filter(WebCsrf.isValid(sessionid, _))
    existing match {
      case Some(token) =>
        WebCsrfContext(token, None)
      case None =>
        val token = WebCsrf.issue(sessionid)
        WebCsrfContext(token, Some(StaticFormAppRenderer.PageCookie(
          name = WebCsrf.cookieName,
          content = token,
          path = Some("/"),
          httpOnly = true,
          secure = _is_https_request(req),
          sameSite = Some("Lax")
        )))
    }
  }

  private def _request_csrf_cookie(
    req: org.http4s.Request[IO]
  ): Option[String] =
    req.cookies.find(_.name == WebCsrf.cookieName).map(_.content)

  private def _verify_operation_form_csrf(
    req: org.http4s.Request[IO],
    form: Record
  ): Boolean =
    WebCsrf.verify(
      _session_id_(req),
      _request_csrf_cookie(req),
      form.getString("csrf")
    )

  private def _requires_form_csrf(html: String): Boolean =
    """(?is)<form\b(?=[^>]*\bmethod\s*=\s*["']?post\b)(?=[^>]*\baction\s*=\s*["']?/form/)""".r
      .findFirstIn(html)
      .nonEmpty

  private def _csrf_forbidden_response(
    req: org.http4s.Request[IO],
    componentname: String,
    started: Long
  ): IO[HResponse[IO]] = {
    val error = StructuredHttpError.fromMessage(
      "The form security token is missing, expired, or does not match this browser session. Reload the page and submit the form again.",
      HStatus.Forbidden.code,
      req.uri.path.renderString,
      req.method.name,
      _operation_mode,
      component = Some(componentname)
    )
    _web_error_response(Some(componentname), error).map { response =>
      RuntimeDashboardMetrics.recordHtmlRequest(
        req.method.name,
        req.uri.path.renderString,
        HStatus.Forbidden.code,
        (System.nanoTime() - started) / 1000000L
      )
      response
    }
  }

  private def _with_csrf_cookie(
    page: StaticFormAppRenderer.Page,
    csrf: WebCsrfContext
  ): StaticFormAppRenderer.Page =
    csrf.responsecookie.fold(page)(cookie => page.copy(responseCookies = page.responseCookies :+ cookie))

  private def _is_https_request(
    req: org.http4s.Request[IO]
  ): Boolean =
    req.uri.scheme.exists(_.value.equalsIgnoreCase("https")) ||
      _request_header_value(req, "X-Forwarded-Proto").exists(_.equalsIgnoreCase("https"))

  private def _static_web_page_cache_policy(
    context: WebPageContext,
    req: Option[org.http4s.Request[IO]],
    page: StaticFormAppRenderer.Page
  ): StaticFormAppRenderer.PageCachePolicy = {
    val execution = context.execution
    val ismultiuser = engine.runtimeSubsystem.subsystemUserModeC.toOption.exists(
      _.mode == org.goldenport.cncf.subsystem.SubsystemUserMode.MultiUser
    )
    val ispublic =
      ismultiuser &&
        execution.exists(x => !x.subject.authenticated) &&
        req.exists { request =>
          request.cookies.isEmpty &&
            _session_id_(request).isEmpty &&
            _request_header_value(request, "Authorization").isEmpty
        } &&
        page.responseCookies.isEmpty
    if (ispublic)
      StaticFormAppRenderer.PageCachePolicy.PublicRevalidate
    else
      StaticFormAppRenderer.PageCachePolicy.PrivateNoStore
  }

  private def _session_cookie_names(req: org.http4s.Request[IO]): Vector[String] =
    (_session_cookie_name +: _web_app_session_cookie_name(req).toVector).distinct

  private def _session_cookie_name: String =
    s"textus-session-${NamingConventions.toNormalizedSegment(engine.runtimeSubsystem.name)}"

  private def _web_app_session_cookie_name(req: org.http4s.Request[IO]): Option[String] = {
    val segments = req.uri.path.segments.map(_.decoded()).toVector
    segments match {
      case Vector("web", app, _*) if app.nonEmpty =>
        Some(s"textus-session-${NamingConventions.toNormalizedSegment(app)}")
      case _ =>
        None
    }
  }

  private def _session_cookie(
    sessionid: String
  ): ResponseCookie =
    ResponseCookie(
      name = _session_cookie_name,
      content = sessionid,
      path = Some("/"),
      httpOnly = true,
      sameSite = Some(SameSite.Lax)
    )

  private def _expired_session_cookie: ResponseCookie =
    ResponseCookie(
      name = _session_cookie_name,
      content = "",
      path = Some("/"),
      httpOnly = true,
      sameSite = Some(SameSite.Lax),
      maxAge = Some(0L)
    )

  private def _escape_html(p: String): String =
    Option(p).getOrElse("")
      .replace("&", "&amp;")
      .replace("<", "&lt;")
      .replace(">", "&gt;")
      .replace("\"", "&quot;")
      .replace("'", "&#39;")

  private def _escape_path_segment(p: String): String =
    java.net.URLEncoder.encode(Option(p).getOrElse(""), StandardCharsets.UTF_8)

  private def _escape_uri_path_segment(p: String): String =
    java.net.URLEncoder.encode(Option(p).getOrElse(""), StandardCharsets.UTF_8).replace("+", "%20")

  private def _is_form_enabled(
    app: String,
    service: String,
    operation: String
  ): Boolean =
    engine.webDescriptor.isFormEnabled(Vector(app, service, operation).mkString("."))

  private def _is_web_authorized(
    app: String,
    service: String,
    operation: String,
    req: Option[org.http4s.Request[IO]],
    operationselector: Option[String] = None
  ): Boolean = {
    val selector = Vector(app, service, operation).mkString(".")
    val policy = _operation_security_policy
    val subject = _web_authorization_subject(req, policy)
    val rule = engine.webDescriptor.authorization
      .get(selector)
      .orElse(
        operationselector
          .orElse(_admin_operation_selector(app, service, operation))
          .flatMap(WebOperationAuthorizationPolicy.operationRule(engine.runtimeSubsystem, _, policy))
      )
    val allowed =
      rule match {
        case Some(rule) =>
          WebDescriptorAuthorization.isAllowed(
            rule,
            subject,
            policy.operationMode
          )
        case None =>
          engine.webDescriptor.exposureOf(selector) match {
            case WebDescriptor.Exposure.Protected =>
              subject.normalized.authenticated ||
                (
                  policy.operationMode != org.goldenport.cncf.config.OperationMode.Production &&
                    app != "debug"
                )
            case _ =>
              true
          }
      }
    RuntimeDashboardMetrics.recordAuthorizationDecision(!allowed)
    allowed
  }

  private def _show_runtime_landing: Boolean =
    _operation_security_policy.operationMode != org.goldenport.cncf.config.OperationMode.Production

  private def _is_production_operation_mode: Boolean =
    _operation_mode == org.goldenport.cncf.config.OperationMode.Production

  private def _document_unavailable_in_production(
    label: String
  ): IO[HResponse[IO]] =
    IO.pure(HResponse[IO](HStatus.NotFound).withEntity(s"$label is not available in production"))

  private def _dispatch_component_segment(
    app: String
  ): String =
    _presentation_component(app)
      .map(_.name)
      .map(NamingConventions.toNormalizedSegment)
      .getOrElse(app)

  private def _admin_operation_selector(
    app: String,
    service: String,
    operation: String
  ): Option[String] =
    service match {
      case "admin" =>
        Some(if (app == "system") "admin.config.show" else "admin.entity.list")
      case "admin.jobs" =>
        Some("admin.execution.history")
      case "admin.entities" =>
        Some(if (operation == "index") "admin.entity.list" else "admin.entity.read")
      case "admin.data" =>
        Some(if (operation == "index") "admin.data.list" else "admin.data.read")
      case "admin.views" => Some("admin.view.read")
      case "admin.aggregates" => Some("admin.aggregate.read")
      case "admin.blobs" =>
        Some(if (operation == "index") "admin.entity.list" else "admin.entity.read")
      case "admin.associations" => Some("admin.entity.read")
      case "admin.store" => Some("admin.entity.read")
      case _ => None
    }

  private def _web_authorization_subject(
    req: Option[org.http4s.Request[IO]],
    policy: RuntimeOperationSecurityPolicy
  ): WebDescriptorAuthorization.Subject =
    if (policy.operationMode == OperationMode.Production)
      req.flatMap(_web_authorization_subject_from_session)
        .getOrElse(WebDescriptorAuthorization.Subject())
    else
      req.map { r =>
        _web_authorization_subject_from_session(r).getOrElse {
          val subject = WebDescriptorAuthorization.Subject.fromHttp(r)
          if (!subject.anonymous || _session_id_(r).isEmpty)
            subject
          else
            subject.copy(anonymous = false)
        }
      }.getOrElse(WebDescriptorAuthorization.Subject())

  private def _web_authorization_subject_from_session(
    req: org.http4s.Request[IO]
  ): Option[WebDescriptorAuthorization.Subject] =
    _auth_service.flatMap { service =>
      val authrequest =
        _session_id_(req)
          .map(_session_authentication_request)
          .getOrElse(AuthenticationRequest(_request_attributes(req)))
      given ExecutionContext = ExecutionContext.create()
      service.currentSession(authrequest) match {
        case org.goldenport.Consequence.Success(summary) if summary.authenticated =>
          Some(_web_authorization_subject(summary))
        case _ =>
          None
      }
    }

  private def _session_authentication_request(
    sessionid: String
  ): AuthenticationRequest =
    SessionId.option(sessionid)
      .map(id => AuthenticationRequest(Map("x-textus-session" -> id.value)))
      .getOrElse(AuthenticationRequest(Map.empty))

  private def _web_authorization_subject(
    summary: AuthComponent.SessionSummary
  ): WebDescriptorAuthorization.Subject = {
    val attributes = summary.attributes
    WebDescriptorAuthorization.Subject(
      roles = _web_authorization_tokens(attributes, "role", "roles"),
      scopes = _web_authorization_tokens(attributes, "scope", "scopes"),
      capabilities = summary.capabilities.toSet ++ _web_authorization_tokens(attributes, "capability", "capabilities"),
      privileges = _web_authorization_tokens(attributes, "privilege", "privileges") ++ Set(summary.securityLevel),
      anonymous = !summary.authenticated,
      authenticated = summary.authenticated,
      providerAuthenticated = summary.authenticated
    )
  }

  private def _web_authorization_tokens(
    attributes: Map[String, String],
    keys: String*
  ): Set[String] = {
    val targets = keys.map(_.toLowerCase(java.util.Locale.ROOT)).toSet
    attributes.iterator
      .collect {
        case (key, value) if targets.contains(key.toLowerCase(java.util.Locale.ROOT)) => value
      }
      .flatMap(_.split("[,\\s|]+"))
      .map(_.trim)
      .filter(_.nonEmpty)
      .toSet
  }

  private def _forbidden_error(
    req: org.http4s.Request[IO],
    component: Option[String],
    service: Option[String],
    operation: Option[String]
  ): StructuredHttpError =
    StructuredHttpError.fromConclusion(
      Conclusion.securityPermissionDenied("Forbidden"),
      req.uri.path.renderString,
      req.method.name,
      _operation_mode,
      component = component,
      service = service,
      operation = operation
    )

  private def _forbidden_web(
    req: org.http4s.Request[IO],
    component: Option[String],
    service: Option[String],
    operation: Option[String]
  ): IO[HResponse[IO]] = {
    val error = _forbidden_error(req, component, service, operation)
    _web_error_response(component, error)
  }

  private def _forbidden_api(
    req: org.http4s.Request[IO],
    component: Option[String],
    service: Option[String],
    operation: Option[String]
  ): IO[HResponse[IO]] =
    _structured_error_response(req, _forbidden_error(req, component, service, operation))

  private def _operation_conclusion_api_response(
    req: org.http4s.Request[IO],
    conclusion: Conclusion,
    component: Option[String],
    service: Option[String],
    operation: Option[String]
  ): IO[HResponse[IO]] =
    _structured_error_response(
      req,
      StructuredHttpError.fromConclusion(
        conclusion,
        req.uri.path.renderString,
        req.method.name,
        _operation_mode,
        component = component,
        service = service,
        operation = operation
      )
    )

  private[http] def _web_error_response(
    app: Option[String],
    status: HStatus,
    message: String,
    path: String
  ): IO[HResponse[IO]] = {
    val error = StructuredHttpError.fromMessage(
      message,
      status.code,
      path,
      "GET",
      _operation_mode,
      component = app
    )
    _web_error_response(app, error)
  }

  private[http] def _web_error_response(
    app: Option[String],
    conclusion: Conclusion,
    path: String,
    method: String = "GET"
  ): IO[HResponse[IO]] = {
    val error = StructuredHttpError.fromConclusion(
      conclusion,
      path,
      method,
      _operation_mode,
      component = app
    )
    _web_error_response(app, error)
  }

  private def _web_error_response(
    app: Option[String],
    error: StructuredHttpError
  ): IO[HResponse[IO]] = {
    val resolvedstatus = _http_status(error)
    _web_error_template(app, resolvedstatus.code) match {
      case Some(template) =>
        _html_status(
          _static_form_app_renderer.renderErrorTemplate(app, resolvedstatus.code, error.message, error.path, Some(error), template),
          resolvedstatus
        )
      case None =>
        _html_status(_static_form_app_renderer.renderStructuredErrorPage(app, error), resolvedstatus)
    }
  }

  private def _http_status(error: StructuredHttpError): HStatus =
    HStatus.fromInt(error.status).getOrElse(HStatus.InternalServerError)

  private def _create_form_continuation(
    app: String,
    service: String,
    operation: String,
    form: Record,
    response: HttpResponse,
    chunksize: Int
  ): Http4sHttpServer.FormContinuation = {
    val id = UUID.randomUUID().toString
    val continuation = Http4sHttpServer.FormContinuation(id, app, service, operation, form, response, chunksize)
    _form_continuations.update(id, continuation)
    continuation
  }

  private def _continuation_values(
    continuation: Http4sHttpServer.FormContinuation
  ): Map[String, String] =
    Map(
      "form.continuation" -> continuation.id,
      "paging.chunkSize" -> continuation.chunkSize.toString,
      "paging.href" -> s"/form/${continuation.app}/${continuation.service}/${continuation.operation}/continue/${continuation.id}?page={page}&pageSize={pageSize}${_continuation_total_query(continuation)}"
    )

  private def _continuation_total_query(
    continuation: Http4sHttpServer.FormContinuation
  ): String =
    if (_form_boolean(continuation.form, "paging.includeTotal") || _form_boolean(continuation.form, "includeTotal"))
      "&includeTotal=true"
    else
      ""

  private def _form_chunk_size(form: Record): Int =
    form.getString("paging.chunkSize").flatMap(_.toIntOption).getOrElse(1000)

  private def _form_boolean(
    form: Record,
    key: String
  ): Boolean =
    form.getString(key).exists(_is_truthy)

  private def _form_values(form: Record): Map[String, String] =
    _strip_security_form_values(form.asMap)
      .map { case (k, v) => k -> v.toString }

  private def _operation_form_values(
    app: String,
    service: String,
    operation: String,
    form: Record
  ): Consequence[Map[String, String]] = {
    val operationinput = _strip_framework_form_record(form)
    WebFormValueDecoder.decode(
      engine.webDescriptor,
      app,
      service,
      operation,
      operationinput
    ).map(_strip_blank_update_form_values(app, operation, _)).flatMap(_normalize_boundary_record(app, service, operation, _)).map { record =>
      record.asMap.map { case (k, v) => k -> _operation_form_value(v) }
    }
  }

  private def _operation_form_value(value: Any): String =
    value match {
      case xs: Vector[?] => xs.map(_.toString).mkString(",")
      case xs: Seq[?] => xs.map(_.toString).mkString(",")
      case x => Option(x).map(_.toString).getOrElse("")
    }

  private def _operation_form_values_for_rerender(
    app: String,
    service: String,
    operation: String,
    form: Record
  ): Map[String, String] =
    _operation_form_values(app, service, operation, form) match {
      case Consequence.Success(values) => values
      case Consequence.Failure(_) => _form_values(form)
    }

  private def _normalize_boundary_record(
    app: String,
    service: String,
    operation: String,
    record: Record
  ): Consequence[Record] =
    RecordKeyNaming.normalizeKnownKeys(record, _operation_known_keys(app, service, operation))

  private def _operation_known_keys(
    app: String,
    service: String,
    operation: String
  ): Set[String] =
    (for {
      component <- _component(app)
      operationdef <- _protocol_operation_definition_for_route(component, service, operation)
    } yield {
      operationdef.specification.request.parameters.toVector.map(_.name).toSet
    }).getOrElse(Set.empty) ++ _job_input_form_keys

  private def _job_input_form_keys: Set[String] =
    Set(
      "cncf.job.input",
      "cncf.job.input.fieldName",
      "cncf.job.input.filename",
      "cncf.job.input.contentType",
      "cncf.job.input.byteSize",
      "cncf.job.input.sha256",
      "cncf.job.input.retention",
      "cncf.job.input.ttlSeconds",
      "cncf.job.input.createdAt",
      "cncf.job.input.storage",
      "cncf.job.input.inlineBase64",
      "cncf.job.input.blobId"
    )

  private def _strip_framework_form_values(
    values: Map[String, Any]
  ): Map[String, Any] =
    values.filterNot { case (k, _) => _is_framework_or_security_form_key(k) || _is_form_context_key(k) }

  private def _strip_framework_form_record(
    record: Record
  ): Record =
    Record(record.fields.filterNot(field => _is_framework_or_security_form_key(field.key) || _is_form_context_key(field.key)))

  private def _strip_blank_update_form_values(
    app: String,
    operation: String,
    record: Record
  ): Record =
    _component(app).toVector
      .flatMap(_.operationDefinitions)
      .find(definition => NamingConventions.equivalentByNormalized(definition.name, operation))
      .map(OperationUpdateFormNormalizer.normalize(_, record))
      .getOrElse(record)

  private def _framework_passthrough_form_values(
    form: Record
  ): Vector[(String, String)] =
    _job_input_form_keys.toVector.flatMap { key =>
      form.getString(key).filter(_.nonEmpty).map(key -> _)
    }

  private def _strip_security_form_values(
    values: Map[String, Any]
  ): Map[String, Any] =
    values.filterNot { case (k, _) => _is_framework_or_security_form_key(k) }

  private def _is_framework_or_security_form_key(
    key: String
  ): Boolean =
    key.startsWith("textus.admin.") ||
      key.startsWith("textus.download.") ||
      key == "textus.download" ||
      key.startsWith("cncf.security.") ||
      key.startsWith("security.") ||
      key == "principalId" ||
      key == "principal_id" ||
      key == "subjectId" ||
      key == "subject_id" ||
      key == "privilege" ||
      key == "capability" ||
      key == "capabilities"

  private def _is_form_context_key(
    key: String
  ): Boolean =
    _static_form_app_renderer.isHiddenFormContextKey(key)

  private def _html(p: StaticFormAppRenderer.Page): IO[HResponse[IO]] =
    _html(p, None)

  private def _html(
    p: StaticFormAppRenderer.Page,
    appname: Option[String]
  ): IO[HResponse[IO]] =
    _html_content(p, appname)

  private def _html(
    req: Option[org.http4s.Request[IO]],
    p: StaticFormAppRenderer.Page,
    appname: Option[String]
  ): IO[HResponse[IO]] =
    _html_content(req, p, appname, None)

  private def _html_in_app_shell(
    req: org.http4s.Request[IO],
    app: String,
    page: Vector[String],
    sourcepage: StaticFormAppRenderer.Page
  ): IO[HResponse[IO]] = {
    val content = _app_shell_rewrite_links(_html_body_fragment(sourcepage.body), app)
    engine.webDescriptor.staticPageDisplay(app, page) match {
      case WebDescriptor.PageDisplay.ApplicationShell =>
        _web_app_static_page(Some(app), app, page, content, Some(req)) match {
          case Consequence.Success(page) =>
            _html_content(Some(req), page, Some(app), Some(app))
          case Consequence.Failure(conclusion) =>
            _web_error_response(Some(app), conclusion, s"/web/${app}/${page.mkString("/")}")
        }
      case WebDescriptor.PageDisplay.Standalone =>
        val body =
          if (engine.webDescriptor.staticPageBackButton(app, page))
            _standalone_back_button(app) + content
          else
            content
        _html_content(Some(req), sourcepage.copy(body = body), Some(app), Some(app))
    }
  }

  private def _standalone_back_button(
    app: String
  ): String =
    s"""<section class="container-fluid px-4 pt-3"><a class="btn btn-outline-secondary btn-sm" href="/web/${_escape_html(NamingConventions.toNormalizedSegment(app))}">Back to application</a></section>"""

  private def _html_body_fragment(
    html: String
  ): String = {
    val pattern = "(?is).*<body[^>]*>(.*)</body>.*".r
    val body = html match {
      case pattern(body) => body.trim
      case _ => html
    }
    body.
      replaceAll("(?is)<script[^>]*>.*?</script>", "").
      replaceAll("(?is)</?main\\b[^>]*>", "").
      trim
  }

  private def _app_shell_rewrite_links(
    html: String,
    app: String
  ): String = {
    val appbase = s"/web/${NamingConventions.toNormalizedSegment(app)}"
    html.
      replace("""href="/web/tag/tags""", s"""href="${appbase}/tags""").
      replace("""action="/web/tag/tags""", s"""action="${appbase}/tags""")
  }

  private def _html_content(
    page: StaticFormAppRenderer.Page,
    appname: Option[String]
  ): IO[HResponse[IO]] =
    _html_content(page, appname, None)

  private def _html_content(
    page: StaticFormAppRenderer.Page,
    appname: Option[String],
    componentname: Option[String]
  ): IO[HResponse[IO]] =
    IO.pure(
      _with_page_cookies(page,
        _with_page_cache_policy(page,
          _with_content_language(
            HResponse[IO](HStatus.Ok)
              .withEntity(_themed_html(page.body, appname, componentname))
              .withContentType(`Content-Type`(MediaType.text.html, Some(Charset.`UTF-8`))),
            page.contentLanguage
          )
        )
      )
    )

  private def _html_content(
    body: String,
    appname: Option[String]
  ): IO[HResponse[IO]] =
    _html_content(StaticFormAppRenderer.Page(body), appname)

  private def _html_content(
    body: String,
    appname: Option[String],
    componentname: Option[String]
  ): IO[HResponse[IO]] =
    _html_content(StaticFormAppRenderer.Page(body), appname, componentname)

  private def _html_content(
    req: Option[org.http4s.Request[IO]],
    page: StaticFormAppRenderer.Page,
    appname: Option[String],
    componentname: Option[String]
  ): IO[HResponse[IO]] = {
    val html = _themed_html(page.body, appname, componentname)
    req match {
      case Some(request) if _is_demo_assist_manifest_request(request) =>
        _demo_assist_manifest_response(html)
      case requestoption =>
        val response =
          _with_content_language(
            HResponse[IO](HStatus.Ok)
              .withEntity(html)
              .withContentType(`Content-Type`(MediaType.text.html, Some(Charset.`UTF-8`))),
            page.contentLanguage
          )
        val withcookies = _with_page_cookies(page, _with_page_cache_policy(page, response))
        val completed = componentname
          .filter(name => requestoption.exists(request => _request_flash_cookie(request, name).nonEmpty))
          .fold(withcookies)(name => withcookies.addCookie(_expired_flash_cookie(name)))
        IO.pure(completed)
    }
  }

  private def _request_flash_cookie(
    req: org.http4s.Request[IO],
    componentname: String
  ): Option[String] =
    req.cookies.find(_.name == WebFlash.cookieName(_dispatch_component_segment(componentname))).map(_.content)

  private def _flash_cookie(
    componentname: String,
    variant: String,
    messagekey: String
  ): Option[ResponseCookie] =
    WebFlash.encode(WebFlash.Value(variant, messagekey)).map { content =>
      ResponseCookie(
        name = WebFlash.cookieName(_dispatch_component_segment(componentname)),
        content = content,
        path = Some("/web"),
        httpOnly = true,
        sameSite = Some(SameSite.Lax),
        maxAge = Some(WebFlash.MaxAgeSeconds)
      )
    }

  private def _expired_flash_cookie(componentname: String): ResponseCookie =
    ResponseCookie(
      name = WebFlash.cookieName(_dispatch_component_segment(componentname)),
      content = "",
      path = Some("/web"),
      httpOnly = true,
      sameSite = Some(SameSite.Lax),
      maxAge = Some(0L)
    )

  private def _html_content(
    req: Option[org.http4s.Request[IO]],
    body: String,
    appname: Option[String],
    componentname: Option[String]
  ): IO[HResponse[IO]] =
    _html_content(req, StaticFormAppRenderer.Page(body), appname, componentname)

  private def _with_page_cookies(
    page: StaticFormAppRenderer.Page,
    response: HResponse[IO]
  ): HResponse[IO] =
    page.responseCookies.foldLeft(response) { (z, cookie) =>
      z.addCookie(ResponseCookie(
        name = cookie.name,
        content = cookie.content,
        path = cookie.path,
        httpOnly = cookie.httpOnly,
        secure = cookie.secure,
        sameSite = cookie.sameSite.flatMap(_same_site),
        maxAge = cookie.maxAge
      ))
    }

  private def _with_page_cache_policy(
    page: StaticFormAppRenderer.Page,
    response: HResponse[IO]
  ): HResponse[IO] =
    page.cachePolicy.fold(response) { policy =>
      val cached = response.putHeaders(Header.Raw(CIString("Cache-Control"), policy.cacheControl))
      if (policy.vary.isEmpty)
        cached
      else
        cached.putHeaders(Header.Raw(CIString("Vary"), policy.vary.mkString(", ")))
    }

  private def _same_site(value: String): Option[SameSite] =
    value.trim.toLowerCase(java.util.Locale.ROOT) match {
      case "strict" => Some(SameSite.Strict)
      case "lax" => Some(SameSite.Lax)
      case "none" => Some(SameSite.None)
      case _ => None
    }

  private def _with_content_language(
    response: HResponse[IO],
    language: Option[String]
  ): HResponse[IO] =
    language.map(_.trim).filter(_.nonEmpty).fold(response) { value =>
      response.putHeaders(Header.Raw(CIString("Content-Language"), value))
    }

  private def _is_demo_assist_manifest_request(
    req: org.http4s.Request[IO]
  ): Boolean =
    req.uri.query.params
      .get(Http4sHttpServer.DEMO_ASSIST_MANIFEST_QUERY_KEY)
      .exists(_.trim.equalsIgnoreCase("json"))

  private def _is_demo_assist_manifest_disabled(
    req: org.http4s.Request[IO]
  ): Boolean =
    _is_demo_assist_manifest_request(req) && !_operation_security_policy.webDemoAssistEnabled

  private def _demo_assist_manifest_response(
    html: String
  ): IO[HResponse[IO]] =
    if (!_operation_security_policy.webDemoAssistEnabled)
      IO.pure(HResponse[IO](HStatus.NotFound).withEntity("Web demo assist manifest is disabled"))
    else {
      val json = WebDemoAssistManifest.fromHtml(html).toJson.noSpaces
      IO.pure(
        HResponse[IO](HStatus.Ok)
          .withEntity(json)
          .withContentType(`Content-Type`(MediaType.application.json, Some(Charset.`UTF-8`)))
      )
    }

  private def _html_status(p: StaticFormAppRenderer.Page, status: HStatus): IO[HResponse[IO]] =
    _html_status(p, status, None)

  private def _html_status(
    p: StaticFormAppRenderer.Page,
    status: HStatus,
    appname: Option[String]
  ): IO[HResponse[IO]] =
    IO.pure(
      _with_page_cookies(p,
        _with_page_cache_policy(p,
          _with_content_language(
            HResponse[IO](status)
              .withEntity(_themed_html(p.body, appname, None))
              .withContentType(`Content-Type`(MediaType.text.html, Some(Charset.`UTF-8`))),
            p.contentLanguage
          )
        )
      )
    )

  private def _themed_html(
    body: String,
    appname: Option[String],
    componentname: Option[String] = None
  ): String = {
    val descriptor = engine.webDescriptor
    val baseassets = appname
      .map(name => descriptor.assets.merge(descriptor.appAssets(name)))
      .getOrElse(descriptor.assets)
    val customized = _page_customized_html(body, componentname, appname)
    val themed = StaticFormAppLayout.completeThemeAssets(
      customized,
      descriptor.themeFor(appname).toLayoutOptions
    )
    val debugjs =
      if (_is_development_operation_mode(_operation_mode))
        Vector("/web/assets/textus-form-debug.js", "/web/assets/textus-calltree.js")
      else
        Vector.empty
    StaticFormAppLayout.completeDeclaredAssets(
      themed,
      StaticFormAppLayout.AssetCompletionOptions(
        declaredCss = baseassets.css,
        declaredJs = baseassets.js ++ debugjs,
        favicon = baseassets.favicon
      )
    )
  }

  private def _page_customized_html(
    body: String,
    componentname: Option[String],
    appname: Option[String]
  ): String =
    engine.webDescriptor.pageCustomization(componentname, appname) match {
      case Some(page) =>
        _insert_before(
          body,
          "</body>",
          _page_customization_script(page)
        )
      case None =>
        body
    }

  private def _page_customization_script(
    page: WebDescriptor.PageCustomization
  ): String = {
    val json = _page_customization_json(page).noSpaces.replace("</", "<\\/")
    s"""|  <script id="textus-page-customization" type="application/json">${json}</script>
        |  <script>
        |    (function() {
        |      const source = document.getElementById("textus-page-customization");
        |      if (!source) return;
        |      let config = {};
        |      try { config = JSON.parse(source.textContent || "{}"); } catch (_) { return; }
        |
        |      function text(role, value) {
        |        if (!value) return;
        |        document.querySelectorAll("[data-textus-role='" + role + "']").forEach(function(node) {
        |          node.textContent = value;
        |        });
        |      }
        |
        |      function esc(name) {
        |        if (window.CSS && CSS.escape) return CSS.escape(name);
        |        return String(name).replace(/["'\\\\\\]]/g, "\\\\$$&");
        |      }
        |
        |      function input(name) {
        |        return document.querySelector("[name='" + esc(name) + "']");
        |      }
        |
        |      function applyControl(name, control) {
        |        const field = document.querySelector("[data-textus-field='" + esc(name) + "']");
        |        const element = input(name);
        |        if (control.label && field) {
        |          const label = field.querySelector("label");
        |          if (label) label.textContent = control.label;
        |        }
        |        if (control.help && field) {
        |          const help = field.querySelector(".form-text");
        |          if (help) help.textContent = control.help;
        |        }
        |        if (control.placeholder && element) element.setAttribute("placeholder", control.placeholder);
        |        if (control.defaultValue !== undefined && control.defaultValue !== null && element && !element.value) element.value = control.defaultValue;
        |      }
        |
        |      function fieldRequired(name) {
        |        const element = input(name);
        |        return !!(element && element.required);
        |      }
        |
        |      function hideField(name) {
        |        const field = document.querySelector("[data-textus-field='" + esc(name) + "']");
        |        if (field) field.classList.add("d-none");
        |      }
        |
        |      function showField(name) {
        |        const field = document.querySelector("[data-textus-field='" + esc(name) + "']");
        |        if (field) field.classList.remove("d-none");
        |      }
        |
        |      function reorder(fields) {
        |        if (!fields || !fields.length) return;
        |        const first = document.querySelector("[data-textus-field]");
        |        if (!first || !first.parentElement) return;
        |        const parent = first.parentElement;
        |        fields.forEach(function(name) {
        |          const field = document.querySelector("[data-textus-field='" + esc(name) + "']");
        |          if (field && field.parentElement === parent) parent.appendChild(field);
        |        });
        |      }
        |
        |      if (config.title) document.title = config.title;
        |      text("heading", config.heading);
        |      text("subtitle", config.subtitle);
        |      text("submit", config.submitLabel);
        |
        |      const controls = config.controls || {};
        |      Object.keys(controls).forEach(function(name) { applyControl(name, controls[name] || {}); });
        |      if (config.fields && config.fields.length) {
        |        const allowed = new Set(config.fields);
        |        document.querySelectorAll("[data-textus-field]").forEach(function(field) {
        |          const name = field.getAttribute("data-textus-field");
        |          if (allowed.has(name)) {
        |            showField(name);
        |          } else {
        |            const control = controls[name] || {};
        |            if (!fieldRequired(name) || (control.defaultValue !== undefined && control.defaultValue !== null)) {
        |              applyControl(name, control);
        |              hideField(name);
        |            }
        |          }
        |        });
        |        reorder(config.fields);
        |      }
        |    })();
        |  </script>
        |""".stripMargin
  }

  private def _page_customization_json(
    page: WebDescriptor.PageCustomization
  ): Json =
    Json.obj(
      "title" -> _json_option(page.title),
      "heading" -> _json_option(page.heading),
      "subtitle" -> _json_option(page.subtitle),
      "submitLabel" -> _json_option(page.submitLabel),
      "fields" -> Json.arr(page.fields.map(Json.fromString)*),
      "controls" -> Json.obj(page.controls.toVector.sortBy(_._1).map {
        case (name, control) => name -> _form_control_json(control)
      }*)
    )

  private def _form_control_json(
    control: WebDescriptor.FormControl
  ): Json = {
    val optional = Vector(
      control.label.map("label" -> Json.fromString(_)),
      control.help.map("help" -> Json.fromString(_)),
      control.placeholder.map("placeholder" -> Json.fromString(_)),
      control.defaultValue.map("defaultValue" -> Json.fromString(_))
    ).flatten
    Json.obj(
      (optional :+ ("hidden" -> Json.fromBoolean(control.hidden)))*
    )
  }

  private def _json_option(value: Option[String]): Json =
    value.map(Json.fromString).getOrElse(Json.Null)

  private def _insert_before(
    html: String,
    marker: String,
    insertion: String
  ): String = {
    val index = html.toLowerCase(java.util.Locale.ROOT).lastIndexOf(marker.toLowerCase(java.util.Locale.ROOT))
    if (index < 0)
      html + "\n" + insertion
    else
      html.substring(0, index) + insertion + html.substring(index)
  }

  private def _json(p: StaticFormAppRenderer.Page): IO[HResponse[IO]] =
    IO.pure(
      HResponse[IO](HStatus.Ok)
        .withEntity(p.body)
        .withContentType(`Content-Type`(MediaType.application.json, Some(Charset.`UTF-8`)))
    )

  private def _error_json_response(
    error: StructuredHttpError
  ): IO[HResponse[IO]] =
    IO.pure(
      HResponse[IO](HStatus.fromInt(error.status).getOrElse(HStatus.InternalServerError))
        .withEntity(error.envelopeJson)
        .withContentType(`Content-Type`(MediaType.application.json, Some(Charset.`UTF-8`)))
    )

  private def _error_yaml_response(
    error: StructuredHttpError
  ): IO[HResponse[IO]] =
    IO.pure(
      HResponse[IO](HStatus.fromInt(error.status).getOrElse(HStatus.InternalServerError))
        .withEntity(error.envelopeYaml)
        .withContentType(`Content-Type`(_yaml_media_type, Some(Charset.`UTF-8`)))
    )

  private def _structured_error_response(
    req: org.http4s.Request[IO],
    error: StructuredHttpError
  ): IO[HResponse[IO]] = {
    _to_http_request(req).map { decoded =>
      val physical = decoded.toOption.getOrElse(HttpRequest.fromPath(HttpRequest.GET, req.uri.path.renderString,
        query = _query_record(req), header = _disclosure_header_record(req),
        context = HttpContext(None, None, Some(req.uri.renderString))))
      val selected = (for {
        name <- error.component
        component <- _component(name)
        service <- error.service
        operation <- error.operation
        definition <- _protocol_operation_definition_for_route(component, service, operation)
      } yield component -> OperationConfidentiality.combined(component, definition.name, Some(definition)))
      val confidentiality = selected.map(_._2).getOrElse(Map.empty)
      val disclosure = selected.map { case (component, fields) =>
        OperationConfidentiality.withEntities(component, fields)
      }.getOrElse(confidentiality)
      val credentials = ConclusionDisclosure.credentials(Some(physical), confidentiality = confidentiality)
      val record = error._envelope_record(ConclusionDisclosure.detail(physical), disclosure, credentials)
      val yaml = _prefers_yaml(Some(req))
      val plain = _prefers_plain_text(Some(req)) && !yaml
      val body = if (yaml) RecordEncoder.yaml(record)
        else if (plain) Http4sHttpServer._plain_structured_error_body(record.getRecord("error").getOrElse(Record.empty))
        else RecordEncoder.json(record)
      val mime = if (yaml) _yaml_media_type else if (plain) MediaType.text.plain else MediaType.application.json
      HResponse[IO](HStatus.fromInt(error.status).getOrElse(HStatus.InternalServerError))
        .withEntity(body).withContentType(`Content-Type`(mime, Some(Charset.`UTF-8`)))
    }
  }

  private def _not_found_api_response(
    req: org.http4s.Request[IO],
    message: String,
    component: Option[String] = None,
    service: Option[String] = None,
    operation: Option[String] = None
  ): IO[HResponse[IO]] =
    _structured_error_response(
      req,
      StructuredHttpError.fromMessage(
        message,
        HStatus.NotFound.code,
        req.uri.path.renderString,
        req.method.name,
        _operation_mode,
        component = component,
        service = service,
        operation = operation
      )
    )

  private def _yaml_media_type: MediaType =
    MediaType.parse("application/yaml").fold(_ => MediaType.text.plain, identity)

  private def _operation_mode: OperationMode =
    _operation_security_policy.operationMode

  private def _to_plain_form_record(
    req: org.http4s.Request[IO]
  ): IO[Record] =
    req.body.compile.to(Array).map { bytes =>
      val text = new String(bytes.toArray, java.nio.charset.StandardCharsets.UTF_8)
      val base =
        if (text.trim.isEmpty) Record.empty
        else HttpRequest.parseQuery(text)
      base.getString("fields") match {
        case Some(fields) =>
          base.removeKeys(Set("fields")).concatPreservingFields(_fields_to_record(fields))
        case None =>
          base
      }
    }

  private def _to_form_record(
    req: org.http4s.Request[IO]
  ): IO[Record] =
    if (_is_multipart(req.headers.get[`Content-Type`]))
      _to_multipart_form_record(req)
    else
      _to_plain_form_record(req)

  private def _to_multipart_form_record(
    req: org.http4s.Request[IO]
  ): IO[Record] =
    _multipart_form_entries(req).map { values =>
      if (values.isEmpty) Record.empty else Record.create(values)
    }

  private def _fields_to_record(text: String): Record = {
    val trimmedtext = text.trim
    if (!trimmedtext.contains("\n") && trimmedtext.contains("&")) {
      HttpRequest.parseQuery(trimmedtext)
    } else {
      val pairs = text.linesIterator.toVector.flatMap { line =>
        val trimmed = line.trim
        if (trimmed.isEmpty) {
          None
        } else {
          val i = trimmed.indexOf("=")
          if (i < 0) {
            Some(trimmed -> "")
          } else {
            Some(trimmed.take(i).trim -> trimmed.drop(i + 1).trim)
          }
        }
      }
      if (pairs.isEmpty) Record.empty else Record.create(pairs)
    }
  }

  private def _to_http_request(
    req: org.http4s.Request[IO],
    pathoverride: Option[String] = None
  ): IO[Consequence[HttpRequest]] = {
    val method = req.method match {
      case org.http4s.Method.GET => HttpRequest.GET
      case org.http4s.Method.POST => HttpRequest.POST
      case org.http4s.Method.PUT => HttpRequest.PUT
      case org.http4s.Method.DELETE => HttpRequest.DELETE
      case _ => HttpRequest.GET
    }
    val query = _query_record(req)
    val transports = _credential_transports(req)
    val header = _disclosure_header_record(req)
    val origin = _request_origin(req)
    val context = HttpContext(
      scheme = req.uri.scheme.map(_.value).orElse(origin.map(_._1)),
      authority = req.uri.authority.map(_.renderString).orElse(origin.map(_._2)),
      originalUri = Some(req.uri.renderString)
    )
    val path = pathoverride.getOrElse(req.uri.path.renderString)
    val contenttypeheader = req.headers.get[`Content-Type`]

    val decoded: IO[Consequence[HttpRequest]] =
      if (_is_multipart(contenttypeheader))
        _to_multipart_http_request(req, method, path, query, header, context).map(Consequence.success(_))
      else
        _to_regular_http_request(req, method, path, query, header, context, contenttypeheader)
    decoded.map(_.map(request =>
      SecurityAuthenticationProvenance.withCredentialTransports(request, transports)))
  }

  private def _credential_transports(
    req: org.http4s.Request[IO]
  ): SecurityContext.CredentialTransports = {
    val headers = req.headers.headers
    val configuredcookies = _session_cookie_names(req).map(_.toLowerCase(java.util.Locale.ROOT)).toSet
    val sessioncookie = headers.filter(_.name.toString.equalsIgnoreCase("Cookie")).exists { header =>
      header.value.split(";").exists { part =>
        val name = part.takeWhile(_ != '=').trim.toLowerCase(java.util.Locale.ROOT)
        configuredcookies.contains(name) || name == "textus-session" || name == "cncf-session" ||
          name.startsWith("textus-session-") || name.startsWith("cncf-session-")
      }
    }
    SecurityContext.CredentialTransports(
      authorizationHeader = headers.exists(_.name.toString.equalsIgnoreCase("Authorization")),
      bearerHeader = headers.exists(header => header.name.toString.equalsIgnoreCase("Authorization") &&
        header.value.trim.regionMatches(true, 0, "Bearer ", 0, 7)),
      sessionHeader = headers.exists(header => Set("x-textus-session", "x-cncf-session")
        .contains(header.name.toString.toLowerCase(java.util.Locale.ROOT))),
      sessionCookie = sessioncookie
    )
  }

  private def _query_record(
    req: org.http4s.Request[IO]
  ): Record =
    HttpRequest.parseQuery(req.uri.query.renderString)

  private def _query_values(
    req: org.http4s.Request[IO]
  ): Map[String, String] =
    _query_record(req).asMap.iterator.map {
      case (k, v) => k -> Option(v).map(_.toString).getOrElse("")
    }.toMap

  private def _is_multipart(contenttype: Option[`Content-Type`]): Boolean =
    contenttype.exists { header =>
      header.mediaType.mainType.equalsIgnoreCase("multipart") &&
        header.mediaType.subType.equalsIgnoreCase("form-data")
    }

  private def _request_origin(
    req: org.http4s.Request[IO]
  ): Option[(String, String)] = {
    val scheme =
      req.uri.scheme.map(_.value)
        .orElse(_header_value(req, "X-Forwarded-Proto").map(_.takeWhile(_ != ',').trim).filter(_.nonEmpty))
        .orElse(Some("http"))
    val authority =
      req.uri.authority.map(_.renderString)
        .orElse(_header_value(req, "X-Forwarded-Host").map(_.takeWhile(_ != ',').trim).filter(_.nonEmpty))
        .orElse(_header_value(req, "Host").map(_.trim).filter(_.nonEmpty))
    for {
      s <- scheme
      a <- authority
    } yield s -> a
  }

  private def _header_value(
    req: org.http4s.Request[IO],
    name: String
  ): Option[String] =
    req.headers.headers
      .find(_.name.toString.equalsIgnoreCase(name))
      .map(_.value)
      .map(_.trim)
      .filter(_.nonEmpty)

  private def _to_regular_http_request(
    req: org.http4s.Request[IO],
    method: HttpRequest.Method,
    path: String,
    query: Record,
    header: Record,
    context: HttpContext,
    contenttypeheader: Option[`Content-Type`]
  ): IO[Consequence[HttpRequest]] =
    req.body.compile.to(Array).map { bytes =>
      val isformurlencoded = contenttypeheader.exists { header =>
        header.mediaType.mainType.equalsIgnoreCase("application") &&
          header.mediaType.subType.equalsIgnoreCase("x-www-form-urlencoded")
      }
      val isjson = contenttypeheader.exists { header =>
        header.mediaType.mainType.equalsIgnoreCase("application") &&
          header.mediaType.subType.equalsIgnoreCase("json")
      }
      val rawmutation = engine.runtimeSubsystem._http_operation(HttpRequest.fromPath(
        method = method, path = path, query = query, header = header, context = context)).exists {
          case selected: org.goldenport.cncf.display.DisplayMutationHttpOperation => selected._raw_mutation_body
          case _ => false
        }
      val decoded: Consequence[(Option[Bag], Record)] =
        if (bytes.isEmpty) {
          Consequence.success((None, Record.empty))
        } else if (rawmutation) {
          Consequence.success((Some(Bag.binary(bytes.toArray)), Record.empty))
        } else if (isformurlencoded) {
          val text = new String(bytes, java.nio.charset.StandardCharsets.UTF_8)
          Consequence.success((None, HttpRequest.parseQuery(text)))
        } else if (isjson) {
          val text = new String(bytes, java.nio.charset.StandardCharsets.UTF_8)
          val segments = path.split("/").toVector.filter(_.nonEmpty)
          val operation = segments match {
            case Vector(app, service, opname) =>
              _component(app).flatMap(component => _protocol_operation_definition_for_route(component, service, opname))
            case _ => None
          }
          val metadata = segments match {
            case Vector(app, service, opname) => _operation_definition_for_route(app, service, opname)
            case _ => None
          }
          OperationJsonBodyDecoder.decode(
            text,
            operation.map(_.specification.request.parameters).getOrElse(Seq.empty),
            metadata
          ).map {
            case Some(record) => (None, record)
            case None => (Some(Bag.binary(bytes.toArray)), Record.empty)
          }
        } else {
          Consequence.success((Some(Bag.binary(bytes.toArray)), Record.empty))
        }
      decoded.map { case (bodyoption, formrecord) =>
        HttpRequest.fromPath(
          method = method,
          path = path,
          query = query,
          header = header,
          body = bodyoption,
          context = context,
          form = formrecord
        )
      }
    }

  private def _to_multipart_http_request(
    req: org.http4s.Request[IO],
    method: HttpRequest.Method,
    path: String,
    query: Record,
    header: Record,
    context: HttpContext
  ): IO[HttpRequest] =
    _multipart_form_entries(req).map { values =>
      val form =
        if (values.isEmpty) Record.empty else Record.create(values)
      HttpRequest.fromPath(
        method = method,
        path = path,
        query = query,
        header = header,
        body = None,
        context = context,
        form = form
      )
    }

  private def _multipart_form_entries(
    req: org.http4s.Request[IO]
  ): IO[Vector[(String, Any)]] =
    req.body.compile.to(Array).flatMap { bytes =>
      if (_is_empty_multipart_body(bytes.toArray)) {
        IO.pure(Vector.empty)
      } else {
        val reread = req.withBodyStream(Stream.emits(bytes.toSeq).covary[IO])
        _multipart_form_entries_from_request(reread)
      }
    }

  private def _multipart_form_entries_from_request(
    req: org.http4s.Request[IO]
  ): IO[Vector[(String, Any)]] =
    req.as[Multipart[IO]].flatMap { multipart =>
      multipart.parts.toVector.traverse { part =>
        part.name match {
          case Some(name) if name.nonEmpty =>
            part.body.compile.to(Array).map { bytes =>
              val bag = Bag.binary(bytes.toArray)
              val contenttype =
                part.headers
                  .get[`Content-Type`]
                  .map(_.value)
                  .map(ContentType.parse)
                  .getOrElse(ContentType.APPLICATION_OCTET_STREAM)
              if (_is_multipart_upload_part(name, part.filename)) {
                val body = Vector(name -> MimeBody(contenttype, bag))
                val filename = part.filename.toVector.filter(_.nonEmpty).map(x => s"$name.filename" -> x)
                body ++ filename
              } else {
                Vector(name -> new String(bytes.toArray, StandardCharsets.UTF_8))
              }
            }
          case _ =>
            IO.pure(Vector.empty)
        }
      }.map(_.flatten)
    }

  private def _is_empty_multipart_body(
    bytes: Array[Byte]
  ): Boolean = {
    val text = new String(bytes, StandardCharsets.ISO_8859_1).trim
    text.isEmpty || text.matches("""(?s)^--[^\r\n]+--$""")
  }

  private def _is_multipart_upload_part(
    name: String,
    filename: Option[String]
  ): Boolean =
    filename.exists(_.nonEmpty) ||
      _is_legacy_blob_upload_field(name) ||
      _is_image_attachment_file_field(name)

  private def _is_legacy_blob_upload_field(name: String): Boolean = {
    val prefix = "blob."
    if (!name.startsWith(prefix))
      false
    else {
      val suffix = name.drop(prefix.length)
      val parts = suffix.split("\\.").toVector
      parts match {
        case Vector(role) if role.nonEmpty =>
          true
        case Vector(role, index) if role.nonEmpty && index.forall(_.isDigit) =>
          true
        case _ =>
          false
      }
    }
  }

  private def _is_image_attachment_file_field(name: String): Boolean = {
    val prefix = "imageAttachments."
    if (!name.startsWith(prefix) || !name.endsWith(".file"))
      false
    else {
      val index = name.drop(prefix.length).stripSuffix(".file")
      index.nonEmpty && index.forall(_.isDigit)
    }
  }

  private def _to_http_response(
    res: HttpResponse
  ): IO[org.http4s.Response[IO]] =
    _to_http_response_with_metadata(res, None, None, None, None, RuntimeContext.ExecutionMetadata.empty)

  private def _to_http_execution_response(
    result: HttpExecutionResult,
    req: Option[org.http4s.Request[IO]],
    component: Option[String] = None,
    service: Option[String] = None,
    operation: Option[String] = None
  ): IO[org.http4s.Response[IO]] =
    _to_http_response_with_metadata(result.response, req, component, service, operation, result.metadata)

  private def _to_http_execution_response(
    result: HttpExecutionEnvelope,
    req: Option[org.http4s.Request[IO]],
    component: Option[String],
    service: Option[String],
    operation: Option[String]
  ): IO[org.http4s.Response[IO]] =
    _to_http_response_with_metadata(
      result.response,
      req,
      component,
      service,
      operation,
      result.metadata,
      result.executionResponse
    )

  private def _to_http_response(
    res: HttpResponse,
    req: Option[org.http4s.Request[IO]],
    component: Option[String] = None,
    service: Option[String] = None,
    operation: Option[String] = None
  ): IO[org.http4s.Response[IO]] =
    _to_http_response_with_metadata(res, req, component, service, operation, RuntimeContext.ExecutionMetadata.empty)

  private[http] def _to_http_response_with_metadata(
    res: HttpResponse,
    req: Option[org.http4s.Request[IO]],
    component: Option[String],
    service: Option[String],
    operation: Option[String],
    metadata: RuntimeContext.ExecutionMetadata,
    executionresponse: Option[RuntimeContext.ExecutionResponseMetadata] = None
  ): IO[org.http4s.Response[IO]] = {
    val status = HStatus.fromInt(res.code).getOrElse(HStatus.InternalServerError)
    val mime = MediaType.parse(res.mime.value).fold(_ => MediaType.text.plain, identity)
    val charset: Option[org.http4s.Charset] =
      res.charset.map(c => org.http4s.Charset.fromNioCharset(c))
    val contenttype = `Content-Type`(mime, charset)
    res.getBinary match {
      case Some(binary) if res.code < 400 =>
        return IO.pure(
          Http4sHttpServer._with_execution_metadata_headers(_with_response_headers(HResponse[IO](status), res), metadata, executionresponse)
            .withBodyStream(fs2.io.readInputStream(IO(binary.openInputStream()), 8192, closeAfterUse = true))
            .withContentType(contenttype)
        )
      case _ =>
        ()
    }
    val body = res.getString.getOrElse("")
    if (res.code >= 400 && _is_structured_error_body(res, body)) {
      val mime = MediaType.parse(res.mime.value).fold(_ => MediaType.application.json, identity)
      val charset: Option[org.http4s.Charset] =
        res.charset.map(c => org.http4s.Charset.fromNioCharset(c))
      IO.pure(
        Http4sHttpServer._with_execution_metadata_headers(_with_response_headers(HResponse[IO](status), res), metadata, executionresponse)
          .withEntity(body)
          .withContentType(`Content-Type`(mime, charset))
      )
    } else if (res.code >= 400 && !_prefers_plain_text(req)) {
      val error = StructuredHttpError.fromFallbackHttpResponse(
        res,
        req.map(_.uri.path.renderString).getOrElse(""),
        req.map(_.method.name).getOrElse(""),
        _operation_mode,
        component = component,
        service = service,
        operation = operation
      )
      val projected = req.map(request => _structured_error_response(request, error)).getOrElse(_error_json_response(error))
      projected.map { response =>
        Http4sHttpServer._with_execution_metadata_headers(_with_response_headers(response, res), metadata, executionresponse)
      }
    } else {
      val response =
        Http4sHttpServer._with_execution_metadata_headers(
          _with_response_headers(HResponse[IO](status), res),
          metadata,
          executionresponse
        )
          .withEntity(body)
          .withContentType(contenttype)
      IO.pure(
        _with_entity_revision_validator(response, req, body)
      )
    }
  }

  private[http] def _with_entity_revision_validator(
    response: HResponse[IO],
    request: Option[org.http4s.Request[IO]],
    body: String
  ): HResponse[IO] =
    if (!request.exists(_is_entity_revision_rest_request))
      response
    else
      _entity_revision_from_json(body) match {
        case Some(revision) =>
          response.putHeaders(
            Header.Raw(
              CIString("ETag"),
              EntityRevisionTransport.entityTag(revision)
            )
          )
        case None =>
          response
      }

  private[http] def _entity_revision_from_json(
    body: String
  ): Option[EntityRevision] =
    parse(body).toOption.flatMap { json =>
      val data = json.hcursor.downField("data").focus
      Vector(
        _json_entity_revision(json, Vector("version")),
        data.flatMap(_json_entity_revision(_, Vector("version"))),
        _json_entity_revision(json, Vector("record", "revision")),
        data.flatMap(
          _json_entity_revision(_, Vector("record", "revision"))
        ),
        _json_entity_revision(json, Vector("revision")),
        data.flatMap(_json_entity_revision(_, Vector("revision")))
      ).flatten.headOption
    }

  private def _is_entity_revision_rest_request(
    req: org.http4s.Request[IO]
  ): Boolean = {
    val path = _rest_execution_path(req)
    path == "/admin/entity" || path.startsWith("/admin/entity/")
  }

  private def _json_entity_revision(
    root: io.circe.Json,
    path: Vector[String]
  ): Option[EntityRevision] = {
    val value = path.foldLeft(Option(root)) { (z, name) =>
      z.flatMap(_.hcursor.downField(name).focus)
    }
    value.flatMap { candidate =>
      candidate.asNumber.flatMap(_.toLong)
        .orElse(candidate.asString)
        .flatMap(EntityRevision.createC(_).toOption)
    }
  }

  private def _with_response_headers(
    response: HResponse[IO],
    res: HttpResponse
  ): HResponse[IO] =
    res.header.fields.filterNot(field => HttpFailureTransportMetadata.isInternalHeader(field.key)).foldLeft(response) { (z, field) =>
      z.putHeaders(Header.Raw(CIString(field.key), field.value.single.toString))
    }

  private def _prefers_yaml(
    req: Option[org.http4s.Request[IO]]
  ): Boolean =
    _accept_header(req).exists { value =>
      val lower = value.toLowerCase(java.util.Locale.ROOT)
      lower.contains("application/yaml") || lower.contains("text/yaml") || lower.contains("application/x-yaml")
    }

  private def _prefers_plain_text(
    req: Option[org.http4s.Request[IO]]
  ): Boolean =
    _accept_header(req).exists { value =>
      val lower = value.toLowerCase(java.util.Locale.ROOT)
      lower.contains("text/plain") &&
        !lower.contains("application/json") &&
        !lower.contains("application/yaml") &&
        !lower.contains("text/yaml")
    }

  private def _accept_header(
    req: Option[org.http4s.Request[IO]]
  ): Option[String] =
    req.flatMap(_.headers.headers.find(_.name.toString.equalsIgnoreCase("Accept")).map(_.value))

  private def _is_structured_error_body(
    res: HttpResponse,
    body: String
  ): Boolean =
    HttpFailureTransportMetadata.isStructured(res) ||
      (res.mime.value.toLowerCase(java.util.Locale.ROOT).contains("json") && body.contains("\"error\""))

  private def _page_request(
    req: HRequest[IO]
  ): StaticFormAppRenderer.PageRequest = {
    val params = _query_values(req)
    StaticFormAppRenderer.PageRequest(
      page = params.get("page").flatMap(_.toIntOption).filter(_ > 0).getOrElse(1),
      pageSize = params.get("pageSize").flatMap(_.toIntOption).filter(_ > 0)
        .getOrElse(_static_form_app_renderer.config.defaultPageSize),
      includeTotal = _boolean_param(params, "includeTotal")
    )
  }

  private def _boolean_param(
    params: Map[String, String],
    key: String
  ): Boolean =
    params.get(key).exists(_is_truthy)

  private def _is_truthy(value: String): Boolean =
    value.trim.toLowerCase match {
      case "true" | "yes" | "on" | "1" => true
      case _ => false
    }

}

object Http4sHttpServer {
  private object OAuthCallbackPrincipal extends Principal {
    val id: PrincipalId = PrincipalId("anonymous")
    val attributes: Map[String, String] = Map("anonymous" -> "true")
  }
  private[http] def _plain_structured_error_body(error: Record): String =
    Vector(
      error.getString("message"),
      error.getInt("status").map(value => s"status: $value"),
      error.getString("statusText").map(value => s"statusText: $value"),
      error.getAny("detailCode").collect { case value: Long => s"detailCode: $value" },
      error.getAny("appCode").collect { case value: Long => s"appCode: $value" },
      error.getString("appStatus").map(value => s"appStatus: $value")
    ).flatten.mkString("\n")

  private val _runtime_start_test_adapter = new ThreadLocal[RuntimeStartTestAdapter]()

  private[cncf] final class RuntimeStartTestAdapter {
    private var _fiber: Option[cats.effect.Fiber[IO, Throwable, Unit]] = None

    private[cncf] def start(program: IO[Unit]): Unit = synchronized {
      require(_fiber.isEmpty, "runtime start adapter already owns a server program")
      _fiber = Some(program.start.unsafeRunSync())
    }

    private[cncf] def cancelAndAwait(): Unit = synchronized {
      _fiber.foreach(_.cancel.unsafeRunSync())
      _fiber = None
    }
  }

  private[cncf] def withRuntimeStartTestAdapter[A](
    adapter: RuntimeStartTestAdapter
  )(body: => A): A = {
    val previous = _runtime_start_test_adapter.get()
    _runtime_start_test_adapter.set(adapter)
    try body
    finally {
      if (previous == null)
        _runtime_start_test_adapter.remove()
      else
        _runtime_start_test_adapter.set(previous)
    }
  }

  private[cncf] def startRuntime(server: Http4sHttpServer, args: Array[String]): Unit =
    Option(_runtime_start_test_adapter.get()) match {
      case Some(adapter) => adapter.start(server._server())
      case None => server.start(args)
    }

  final case class DownloadPayload(
    bytes: Array[Byte],
    text: Boolean
  )

  val PORT_PROPERTY_KEY = "textus.server.port"
  val LEGACY_PORT_PROPERTY_KEY = "cncf.server.port"
  val BOUND_BASE_URL_PROPERTY_KEY = "textus.server.bound-base-url"
  val BOUND_APPLICATION_PATH_PROPERTY_KEY = "textus.server.bound-application-path"
  val BOUND_APPLICATION_URL_PROPERTY_KEY = "textus.server.bound-application-url"
  val BOUND_SNAPSHOT_PROPERTY_KEY = "textus.server.bound-snapshot"
  val DEMO_ASSIST_MANIFEST_QUERY_KEY = "textus.demo.manifest"

  private[http] def _with_execution_metadata_headers(
    response: HResponse[IO],
    metadata: RuntimeContext.ExecutionMetadata
  ): HResponse[IO] =
    _with_execution_metadata_headers(response, metadata, None)

  private[http] def _with_execution_metadata_headers(
    response: HResponse[IO],
    metadata: RuntimeContext.ExecutionMetadata,
    executionresponse: Option[RuntimeContext.ExecutionResponseMetadata]
  ): HResponse[IO] =
    executionresponse match {
      case None => response
      case Some(execution) =>
        val withexecution = _replace_response_header(
          _replace_response_header(
            response,
            CIString("X-Textus-Execution-Mode"),
            execution.effectiveMode.toString
          ),
          CIString("X-Textus-Execution-Result"),
          execution.responseKind.transportValue
        )
        execution.responseKind match {
          case RuntimeContext.ExecutionResponseKind.Direct =>
            _remove_response_header(withexecution, CIString("X-Textus-Job-Id"))
          case RuntimeContext.ExecutionResponseKind.AcceptedJob |
              RuntimeContext.ExecutionResponseKind.JobResult =>
            metadata.responseJobId.orElse(metadata.debugJobId).filter(_.nonEmpty) match {
              case Some(jobid) =>
                _replace_response_header(withexecution, CIString("X-Textus-Job-Id"), jobid)
              case None =>
                _remove_response_header(withexecution, CIString("X-Textus-Job-Id"))
            }
        }
    }

  private def _replace_response_header(
    response: HResponse[IO],
    name: CIString,
    value: String
  ): HResponse[IO] =
    response.withHeaders(org.http4s.Headers(
      response.headers.headers.filterNot(_.name == name) :+ Header.Raw(name, value)
    ))

  private def _remove_response_header(
    response: HResponse[IO],
    name: CIString
  ): HResponse[IO] =
    response.withHeaders(org.http4s.Headers(
      response.headers.headers.filterNot(_.name == name)
    ))

  private[http] def _publish_bound_base_url(host: String, port: Int): Unit = {
    sys.props.update(BOUND_BASE_URL_PROPERTY_KEY, _bound_base_url(host, port))
  }

  private def _bound_base_url(host: String, port: Int): String = {
    val clienthost = host match {
      case "0.0.0.0" => "127.0.0.1"
      case "::" | "0:0:0:0:0:0:0:0" => "[::1]"
      case value if value.contains(":") => s"[$value]"
      case value => value
    }
    s"http://$clienthost:$port"
  }

  private[http] def _publish_bound_urls(
    host: String,
    port: Int,
    webdescriptor: WebDescriptor,
    subsystemdescriptor: Option[GenericSubsystemDescriptor],
    fallbackcomponentname: Option[String] = None
  ): Unit = {
    _clear_bound_base_url()
    val baseurl = _bound_base_url(host, port)
    val applicationpath = WebApplicationEntryPolicy.resolve(webdescriptor, subsystemdescriptor, fallbackcomponentname) match {
      case WebApplicationEntryPolicy.Selected(_, _, publishedpath) =>
        sys.props.update(BOUND_APPLICATION_PATH_PROPERTY_KEY, publishedpath)
        // Retain the loopback-compatible absolute value for older launchers;
        // new launchers compose the public authority from the path snapshot.
        sys.props.update(BOUND_APPLICATION_URL_PROPERTY_KEY, s"${baseurl.stripSuffix("/")}$publishedpath")
        Some(publishedpath)
      case _ => None
    }
    // Legacy keys remain available for compatibility. Atomic snapshot readiness
    // is published last so readers cannot combine independent generations.
    sys.props.update(BOUND_BASE_URL_PROPERTY_KEY, baseurl)
    sys.props.update(BOUND_SNAPSHOT_PROPERTY_KEY, _bound_snapshot(baseurl, applicationpath))
  }

  private[http] def _clear_bound_base_url(): Unit =
    Vector(BOUND_SNAPSHOT_PROPERTY_KEY, BOUND_BASE_URL_PROPERTY_KEY, BOUND_APPLICATION_PATH_PROPERTY_KEY, BOUND_APPLICATION_URL_PROPERTY_KEY).foreach(sys.props.remove)

  private def _bound_snapshot(baseurl: String, applicationpath: Option[String]): String =
    s"v1\n$baseurl\n${applicationpath.getOrElse("")}"

  private[http] def fallbackHttpDiagnosticRecord(
    status: Int
  ): Record =
    Record.data(
      "webStatus" -> status,
      "statusText" -> StructuredHttpError.statusText(status)
    ) ++ ConclusionDiagnostics.unknown.toRecord

  final case class JobBadgeCounts(
    active: Int,
    unconfirmed: Int
  )
  object JobBadgeCounts {
    val empty: JobBadgeCounts = JobBadgeCounts(0, 0)
  }

  final case class FormContinuation(
    id: String,
    app: String,
    service: String,
    operation: String,
    form: Record,
    response: HttpResponse,
    chunkSize: Int
  ) {
    def matches(
      app: String,
      service: String,
      operation: String
    ): Boolean =
      this.app == app && this.service == service && this.operation == operation
  }

  def defaultPort: Int =
    sys.props
      .get(PORT_PROPERTY_KEY)
      .orElse(sys.props.get(LEGACY_PORT_PROPERTY_KEY))
      .flatMap(x => scala.util.Try(x.toInt).toOption)
      .getOrElse(8080)

  def forEndpoint(
    engine: HttpExecutionEngine,
    endpoint: ServerEndpointPolicy.Endpoint,
    operationDispatcherOption: Option[WebOperationDispatcher] = None
  ): Http4sHttpServer =
    new Http4sHttpServer(engine, endpoint.port, operationDispatcherOption)._use_endpoint(endpoint)

  def create(): Http4sHttpServer =
    new Http4sHttpServer(HttpExecutionEngine.Factory.engine())
}
