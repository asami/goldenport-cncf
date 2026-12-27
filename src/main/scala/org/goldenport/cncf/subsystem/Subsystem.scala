package org.goldenport.cncf.subsystem

import java.nio.file.{Path, Paths}
import scala.collection.mutable
import scala.deprecatedName
import org.goldenport.Consequence
import org.goldenport.datatype.FileBundle
import org.goldenport.http.{HttpRequest, HttpResponse, HttpStatus}
import org.goldenport.protocol.handler.egress.Egress
import org.goldenport.protocol.spec.{OperationDefinition, ParameterDefinition, ServiceDefinition}
import org.goldenport.record.Record
import org.goldenport.schema.XFileBundle
import org.goldenport.protocol.operation.OperationResponse
import org.goldenport.cncf.action.{Action, QueryAction}
import org.goldenport.cncf.CncfVersion
import org.goldenport.cncf.component.{
  Component,
  ComponentCapabilityId,
  ComponentEventDomain,
  ComponentId,
  ComponentIdentityCompatibilityObserver,
  ComponentInstanceId,
  ComponentSpace
}
import org.goldenport.cncf.component.ComponentFactory
import org.goldenport.cncf.component.ComponentLocator.NameLocator
import org.goldenport.cncf.component.ComponentLocator.ComponentIdLocator
import org.goldenport.cncf.component.builtin.admin.AdminComponent
import org.goldenport.cncf.component.builtin.BuiltinComponentIdentity
import org.goldenport.cncf.component.builtin.debug.DebugComponent
import org.goldenport.cncf.association.{AssociationBindingAttachResult, AssociationBindingWorkflow, AssociationDomain, AssociationRepository, AssociationStoragePolicy}
import org.goldenport.cncf.blob.{BlobAttachmentWorkflow, BlobPayloadSupport, BlobRepository}
import org.goldenport.cncf.context.{ExecutionContext, GlobalRuntimeContext, RuntimeContext, ScopeContext, ScopeKind}
import org.goldenport.cncf.display.{PresentationContextIngress, PresentationContextRuntime}
import org.goldenport.cncf.display.PresentationContextIngress.Origin
import org.goldenport.cncf.entity.{
  ChildEntityBindingSummary,
  ChildEntityBindingWorkflow,
  EntityConcurrencyPolicy,
  EntityMutationAdapterDefaults,
  EntityRevisionTransport
}
import org.goldenport.cncf.http.{HttpDriver, HttpExecutionEnvelope, HttpExecutionResult, StructuredHttpError, WebExecutionResolutionPolicy}
import org.goldenport.cncf.job.{DurableJobRuntimeOwner, DurableJobRuntimeProvider, InMemoryJobEngine, JobEngine}
import org.goldenport.cncf.config.JobDurableRuntimeConfiguration
import org.goldenport.cncf.datastore.{ComponentDataStore, ComponentManagedMutation, ComponentMutationArguments, DataStore}
import org.goldenport.cncf.datastore.sql.SqlDataStore
import org.goldenport.cncf.event.{EventBus, EventEngine, EventReception, EventStore, ManagedEventHistory}
import org.goldenport.cncf.usernotification.UserNotificationEventForwarder
import org.goldenport.cncf.workflow.WorkflowEngine
import org.goldenport.configuration.{ConfigurationBindingCollection, ConfigurationBindingTrace, ResolvedConfiguration}
import org.goldenport.protocol.{Property, Request, Response}

import org.goldenport.cncf.subsystem.resolver.OperationResolver
import org.goldenport.cncf.subsystem.resolver.OperationResolver.ResolutionResult
import org.goldenport.cncf.cli.RunMode
import org.goldenport.cncf.config.{CncfConfigurationBindingDiagnosticCodec, CncfConfigurationParameterCatalog, CncfConfigurationTarget, ConfigurationAccess, ResolvedStandaloneUserProfile, RuntimeExecutionProfileConfiguration, RuntimeOperationSecurityPolicy, RuntimeTestDescriptor}
import org.goldenport.cncf.importer.{StartupImport, StartupImportConfiguration}
import org.goldenport.cncf.path.{AliasResolver, PathPreNormalizer}
import org.goldenport.cncf.protocol.{HttpFailureTransportMetadata, OperationResponseFormatter}
import org.goldenport.cncf.protocol.OperationRequestValidationObserver
import org.goldenport.cncf.naming.NamingConventions
import org.goldenport.cncf.operation.{AssociationBindingOperationDefinition, ChildEntityBindingOperationDefinition, CmlOperationAssociationBinding, CmlOperationChildEntityBinding, CmlOperationDefinition, CmlOperationImageBinding, ImageBindingOperationDefinition}
import org.goldenport.cncf.operation.evaluation.{CmlOperationEvaluationDeclaration, EvaluationAdmissionRequirement, OperationEvaluationActionTask, OperationEvaluationAdmission, OperationEvaluationAdmissionDiagnostic, OperationEvaluationAdmissionRequest, OperationEvaluationAttemptCapture, OperationEvaluationCrossSinkPolicy, OperationEvaluationDeliveryRuntime, OperationEvaluationLimitation, OperationEvaluationLimitationKind, OperationEvaluationOperationIdentity}
import org.goldenport.cncf.security.{AdminAuthorizationPolicy, AuthenticationRequest, IngressSecurityResolver, OperationAuthorization, OperationAuthorizationProvider}
import org.goldenport.cncf.config.{ResolvedParameter, ResolvedParameters}
import org.goldenport.cncf.config.RuntimeConfig
import org.goldenport.cncf.metrics.{ComponentMetricsRegistry, EntityAccessMetricsRegistry}
import org.goldenport.cncf.mcp.client.{CodexMcpRuntimeAssembly, CodexMcpRuntimeConfiguration, McpServerSetId}
import org.goldenport.cncf.operationtool.{OperationToolRuntimeConfiguration, OperationToolRuntimeRegistry, OperationToolSetId}
import org.goldenport.cncf.spi.{ComponentApiResolver, ResolvedSpiBinding, SpiInvoker, SpiOperationSelector}
import org.goldenport.cncf.servicecontainer.{ServiceContainerCleanupOutcome, ServiceContainerDiagnostics, ServiceContainerId, ServiceContainerRuntime, ServiceContainerRuntimeConfiguration}
import org.goldenport.cncf.observability.{ConclusionDisclosure, ServiceContainerRuntimeObservation}
import org.goldenport.cncf.operation.OperationConfidentiality
import org.goldenport.record.io.RecordEncoder
import org.goldenport.datatype.{ContentType, MimeType}
import org.goldenport.bag.Bag

/*
 * @since   Jan.  7, 2026
 *  version Jan. 31, 2026
 *  version Feb.  4, 2026
 *  version Apr. 30, 2026
 *  version Aug. 15, 2026
 *  version Sep.  8, 2026
 *  version Oct. 31, 2026
 *  version Nov. 21, 2026
 * @version Dec. 27, 2026
 * @author  ASAMI, Tomoharu
 */
final class Subsystem(
  val name: String,
  val version: Option[String] = None,
  @deprecatedName("scopecontext", "0.5.2") scopeContext: Option[ScopeContext] = None, // TODO
  @deprecatedName("httpdriver", "0.5.2") val httpDriver: Option[HttpDriver] = None,
  val configuration: ResolvedConfiguration,
  val aliasResolver: AliasResolver = GlobalRuntimeContext.current.map(_.aliasResolver).getOrElse(AliasResolver.empty),
  @deprecatedName("runmode", "0.5.2")
  runMode: RunMode = GlobalRuntimeContext.current.map(_.runtimeMode).getOrElse(RunMode.Server),
  @deprecatedName("operationevaluationcrosssinkpolicyoption", "0.5.2")
  operationEvaluationCrossSinkPolicyOption: Option[OperationEvaluationCrossSinkPolicy] = None,
  private[cncf] systemnode: SystemNode = null
) {
  final case class ExecutionResult(
    response: OperationResponse,
    metadata: RuntimeContext.ExecutionMetadata
  )

  final case class ExecutionEnvelope(
    response: OperationResponse,
    metadata: RuntimeContext.ExecutionMetadata,
    executionResponse: Option[RuntimeContext.ExecutionResponseMetadata]
  ) {
    def toLegacy: ExecutionResult = ExecutionResult(response, metadata)
  }

  final case class FormattedExecutionResult(
    response: Response,
    metadata: RuntimeContext.ExecutionMetadata
  )

  final case class FormattedExecutionEnvelope(
    response: Response,
    metadata: RuntimeContext.ExecutionMetadata,
    executionResponse: Option[RuntimeContext.ExecutionResponseMetadata]
  ) {
    def toLegacy: FormattedExecutionResult = FormattedExecutionResult(response, metadata)
  }

  private var _component_factory: ComponentFactory = new ComponentFactory(
    workingsetclock = _find_global_runtime_context(scopeContext)
      .map(_.executionProfileRuntime.runtimeClock.clock)
      .getOrElse(RuntimeConfig.DEFAULT_EXECUTION_CLOCK.clock)
  )
  // Node configuration is supplied by the runtime factory before this
  // Subsystem exists. Direct construction deliberately receives only the
  // typed default and never grants raw ResolvedConfiguration node authority.
  private val _job_worker_count = _find_global_runtime_context(scopeContext).map { x =>
    RuntimeConfig.jobSchedulerWorkerCountC(x.resolvedConfiguration)
      .getOrElse(throw new IllegalArgumentException("Invalid textus.job.scheduler.worker-count"))
  }
  private val _system_node = Option(systemnode).orElse(SystemNodeConstruction.current).getOrElse(SystemNode.create())
  private val _datastore_binding = _system_node.bind()
  private val _active_datastore_lease = new ThreadLocal[SystemNodeResourceLease]()

  private[cncf] def systemNode: SystemNode = _system_node
  private var _component_space: ComponentSpace = ComponentSpace()
  private var _resolver: OperationResolver = OperationResolver.empty
  private val _job_engine: JobEngine =
    _find_global_runtime_context(scopeContext)
      .map(x => InMemoryJobEngine.create(x.executionProfileRuntime, _job_worker_count.get))
      .getOrElse(InMemoryJobEngine.create())
  private val _event_store: EventStore = EventStoreConstruction.current.getOrElse(EventStore.inMemory)
  private val _event_store_persistence_declaration = EventStorePersistenceConstruction.current
  private val _component_record_storage_declaration = ComponentRecordStorageConstruction.current
  private[cncf] val componentEventDomains = ComponentEventDomainConstruction.current
  private val _component_record_reserved_collections =
    _event_store_persistence_declaration.toVector.flatMap(d =>
      Vector(d.cursorCollection, d.eventCollection, d.deliveryIndexCollection) ++
        d.workflowGrants.flatMap(g => Vector(g.rootCollection, g.continuationCollection)))
  private lazy val _component_record_storage_binding = new ComponentRecordStorageBinding(
    _component_record_storage_declaration,
    _component_record_reserved_collections,
    () => Option(_active_datastore_lease.get()),
    lease => _datastore_binding.inheritLeaseC(lease).map(_ => ()),
    request => resolveManagedComponentDataStoreC(
      org.goldenport.cncf.datastore.ComponentDataStore.Environment(
        ResolvedParameters.fromResolvedConfiguration(configuration), Some(configuration)), request))
  private lazy val _event_store_history_binding = new EventStoreHistoryBinding(
    _event_store_persistence_declaration,
    () => Option(_active_datastore_lease.get()),
    lease => _datastore_binding.inheritLeaseC(lease).map(_ => ()),
    request => resolveManagedComponentDataStoreC(
      org.goldenport.cncf.datastore.ComponentDataStore.Environment(
        ResolvedParameters.fromResolvedConfiguration(configuration), Some(configuration)), request))
  private lazy val _event_bus: EventBus =
    EventBus.default(EventEngine.noop(DataStore.noop(), eventstore = _event_store))
  private lazy val _workflow_engine: WorkflowEngine = WorkflowEngine.inMemory(this)
  private val _event_receptions = mutable.LinkedHashMap.empty[String, EventReception]
  private val _entity_access_metrics: EntityAccessMetricsRegistry = EntityAccessMetricsRegistry.shared
  private val _component_metrics: ComponentMetricsRegistry = ComponentMetricsRegistry.shared
  private val _operation_evaluation_delivery_runtime = new OperationEvaluationDeliveryRuntime()
  private val _site_base_url_keys = Vector(
    RuntimeConfig.siteBaseUrlKey,
    RuntimeConfig.runtimeSiteBaseUrlKey,
    "cncf.site.base-url",
    "cncf.runtime.site.base-url"
  )
  private var _descriptor: Option[GenericSubsystemDescriptor] = None
  private var _assembly_admission_report: Option[SubsystemAssemblyAdmission.Report] = None
  private var _component_api_resolver: ComponentApiResolver = ComponentApiResolver.empty
  private lazy val _spi_invoker: SpiInvoker = SpiInvoker._create(this)
  private var _resolved_security_wiring: ResolvedSecurityWiring = ResolvedSecurityWiring.empty
  private var _controlled_test_execution: Boolean = false
  private var _runtime_configuration_bindings: Option[ConfigurationBindingCollection[CncfConfigurationTarget]] = None
  private var _operational_observation_runtime =
    Option.empty[org.goldenport.cncf.operationalobservation.OperationalObservationRuntime]

  private[cncf] def operationalObservationRuntimeOption:
      Option[org.goldenport.cncf.operationalobservation.OperationalObservationRuntime] = synchronized {
    _operational_observation_runtime
  }
  private var _runtime_operation_security_policy: Option[RuntimeOperationSecurityPolicy] = None
  private var _runtime_execution_profile_configuration: Option[RuntimeExecutionProfileConfiguration] = None
  private var _durable_job_configuration = JobDurableRuntimeConfiguration.default
  private val _durable_job_providers = mutable.HashMap.empty[String, DurableJobRuntimeProvider]
  private var _durable_job_owner = Option.empty[DurableJobRuntimeOwner]
  private var _durable_job_initializing = false
  private var _durable_job_initialized = false
  private var _durable_job_failed = false
  private var _resolved_standalone_user_profile: Option[ResolvedStandaloneUserProfile] = None
  private var _subsystem_user_mode_c: Option[Consequence[SubsystemUserModeResolution]] = None
  private var _user_notification_forwarding_registered: Boolean = false
  private var _service_container_runtime: Option[ServiceContainerRuntime] = None
  private var _mcp_client_runtime: Option[CodexMcpRuntimeAssembly] = None
  private var _operation_tool_runtime: Option[OperationToolRuntimeRegistry] = None
  private val _operation_evaluation_cross_sink_policy =
    operationEvaluationCrossSinkPolicyOption
      .orElse(scopeContext.flatMap(_.operationEvaluationCrossSinkPolicyOption))
      .getOrElse(OperationEvaluationCrossSinkPolicy.disabled)

  private[cncf] def globalRuntimeContextOption: Option[GlobalRuntimeContext] =
    _find_global_runtime_context(scopeContext).orElse(GlobalRuntimeContext.current)

  def globalRuntimeContext: GlobalRuntimeContext =
    globalRuntimeContextOption.getOrElse {
      Consequence.RAISE.UnreachableReached
    }

  @annotation.tailrec
  private def _find_global_runtime_context(p: Option[ScopeContext]): Option[GlobalRuntimeContext] =
    p match {
      case Some(s) => s match {
        case m: GlobalRuntimeContext => Some(m)
        case m => _find_global_runtime_context(m.parent)
      }
      case None => None
    }

  def jobEngine: JobEngine = _job_engine
  def eventStore: EventStore = _event_store
  def eventBus: EventBus = _event_bus
  def workflowEngine: WorkflowEngine = _workflow_engine
  def eventReceptions: Map[String, EventReception] = _event_receptions.toMap
  def entityAccessMetrics: EntityAccessMetricsRegistry = _entity_access_metrics
  def componentMetrics: ComponentMetricsRegistry = _component_metrics
  def serverEmulatorBaseUrl: String = globalRuntimeContext.serverEmulatorBaseUrl
  def descriptor: Option[GenericSubsystemDescriptor] = _descriptor
  def assemblyAdmissionReport: Option[SubsystemAssemblyAdmission.Report] = _assembly_admission_report
  def resolvedSecurityWiring: ResolvedSecurityWiring = _resolved_security_wiring
  def subsystemUserModeC: Consequence[SubsystemUserModeResolution] = synchronized {
    _subsystem_user_mode_c.getOrElse {
      val result = _runtime_configuration_bindings.fold(
        SubsystemUserMode.resolveForSubsystem(configuration, this)
      )(_.binding(CncfConfigurationParameterCatalog.subsystemUserMode).flatMap {
        case Some(binding) => SubsystemUserMode.resolveRuntimeBindingForSubsystem(binding, this)
        case None => SubsystemUserMode.resolveRuntimeBindingAbsentForSubsystem(this)
      })
      _subsystem_user_mode_c = Some(result)
      result
    }
  }

  private[cncf] def admitRuntimeConfigurationBindingsC(
    bindings: ConfigurationBindingCollection[CncfConfigurationTarget]
  ): Consequence[Unit] = synchronized {
    if (bindings == null)
      Consequence.configurationInvalid("runtime Subsystem configuration bindings are required")
    else if (_subsystem_user_mode_c.nonEmpty || _runtime_configuration_bindings.nonEmpty)
      Consequence.configurationInvalid("runtime Subsystem user-mode binding is too late")
    else
      for {
        policy <- RuntimeOperationSecurityPolicy.from(bindings)
        executionprofile <- RuntimeExecutionProfileConfiguration.from(bindings)
        durable <- JobDurableRuntimeConfiguration.from(bindings)
        observations <- bindings.binding(CncfConfigurationParameterCatalog.subsystemOperationalObservationPlan).flatMap {
          case None => Consequence.success(None)
          case Some(_) => org.goldenport.cncf.config.SubsystemInstanceId.default(name).flatMap(
            org.goldenport.cncf.config.SubsystemOperationalObservationConfiguration.admitC(bindings, _))
        }
      } yield {
        _runtime_configuration_bindings = Some(bindings)
        _runtime_operation_security_policy = Some(policy)
        _runtime_execution_profile_configuration = Some(executionprofile)
        _durable_job_configuration = durable
        _operational_observation_runtime = observations
      }
  }

  private[cncf] def _register_durable_job_provider_c(provider: DurableJobRuntimeProvider): Consequence[Unit] = synchronized {
    if (provider == null || !JobDurableRuntimeConfiguration.validProvider(provider.id) ||
        _durable_job_providers.contains(provider.id) || _durable_job_initializing || _durable_job_initialized ||
        _durable_job_failed || _shutdown_in_progress || _shutdown_result.nonEmpty) DurableJobRuntimeOwner.refused
    else { _durable_job_providers.put(provider.id, provider); Consequence.unit }
  }

  private[cncf] def _initialize_durable_job_runtime_c(): Consequence[Unit] = {
    val selected: Consequence[Option[(DurableJobRuntimeProvider, JobDurableRuntimeConfiguration)]] = synchronized {
      if (_shutdown_in_progress || _shutdown_result.nonEmpty || _durable_job_initializing || _durable_job_failed)
        DurableJobRuntimeOwner.refused
      else if (_durable_job_initialized) Consequence.success(None)
      else _durable_job_configuration.providerid match {
        case None => _durable_job_initialized = true; Consequence.success(None)
        case Some(id) => _durable_job_providers.get(id) match {
          case Some(provider) =>
            _durable_job_initializing = true
            Consequence.success(Some(provider -> _durable_job_configuration))
          case None => _durable_job_failed = true; DurableJobRuntimeOwner.refused
        }
      }
    }
    selected.flatMap {
      case None => Consequence.unit
      case Some((provider, configuration)) =>
        // Factory, native probes and recovery run outside the Subsystem monitor.
        val result = provider._start_c(this, configuration, owner => synchronized {
          if (_shutdown_in_progress || _shutdown_result.nonEmpty) DurableJobRuntimeOwner.refused
          else { _durable_job_owner = Some(owner); Consequence.unit }
        })
        synchronized {
          _durable_job_initializing = false
          result match {
            case Consequence.Success(_) => _durable_job_initialized = true
            case _ => _durable_job_failed = true
          }
        }
        result.map(_ => ())
    }
  }

  private[cncf] def admitRuntimeConfigurationBindingsC(
    bindings: ConfigurationBindingCollection[CncfConfigurationTarget],
    profile: SubsystemExecutionProfile
  ): Consequence[Unit] = synchronized {
    if (profile == null)
      Consequence.configurationInvalid("runtime Subsystem execution profile is required")
    else if (profile.currentUserEvidence == SubsystemCurrentUserEvidence.Fixed)
      ResolvedStandaloneUserProfile.resolve(bindings).flatMap { fixed =>
        admitRuntimeConfigurationBindingsC(bindings).map { _ =>
          _resolved_standalone_user_profile = Some(fixed)
        }
      }
    else
      admitRuntimeConfigurationBindingsC(bindings)
  }

  private[cncf] def resolvedStandaloneUserProfile: Option[ResolvedStandaloneUserProfile] =
    _resolved_standalone_user_profile

  private[cncf] def webExecutionResolutionPolicyC: Option[Consequence[WebExecutionResolutionPolicy]] = synchronized {
    _runtime_configuration_bindings.map(_web_execution_resolution_policy)
  }

  private[cncf] def runtimeWebExecutionResolutionPolicyC: Consequence[WebExecutionResolutionPolicy] = synchronized {
    _runtime_configuration_bindings.fold[Consequence[WebExecutionResolutionPolicy]](
      Consequence.configurationInvalid("runtime Web execution policy bindings have not been admitted")
    )(_web_execution_resolution_policy)
  }

  private[cncf] def runtimeWebDescriptorPathC: Consequence[Option[Path]] = synchronized {
    _runtime_configuration_bindings.fold[Consequence[Option[Path]]](
      Consequence.configurationInvalid("runtime Web descriptor bindings have not been admitted")
    )(_.value(CncfConfigurationParameterCatalog.webDescriptor).flatMap { value =>
      try Consequence.success(value.map(path => Paths.get(path).toAbsolutePath.normalize))
      catch { case _: Throwable => Consequence.configurationInvalid("runtime Web descriptor path is invalid") }
    })
  }

  private[cncf] def runtimeComponentDevDirsC: Consequence[Vector[Path]] = synchronized {
    _runtime_configuration_bindings.fold[Consequence[Vector[Path]]](
      Consequence.configurationInvalid("runtime component-development bindings have not been admitted")
    )(_.value(CncfConfigurationParameterCatalog.componentDevDir).flatMap { values =>
      try Consequence.success(values.getOrElse(Vector.empty).map { value =>
        val path = if (value.startsWith("component-dev-dir:")) value.stripPrefix("component-dev-dir:").trim else value.trim
        Paths.get(path).toAbsolutePath.normalize
      }.filter(_.toString.nonEmpty).distinct)
      catch { case _: Throwable => Consequence.configurationInvalid("runtime component-development path is invalid") }
    })
  }

  private[cncf] def runtimeStartupImportConfigurationC: Consequence[StartupImportConfiguration] = synchronized {
    _runtime_configuration_bindings.fold[Consequence[StartupImportConfiguration]](
      Consequence.configurationInvalid("runtime startup-import bindings have not been admitted")
    )(StartupImportConfiguration.from)
  }

  private[cncf] def runtimeOperationSecurityPolicyC: Consequence[RuntimeOperationSecurityPolicy] = synchronized {
    _runtime_operation_security_policy.fold[Consequence[RuntimeOperationSecurityPolicy]](
      Consequence.configurationInvalid("runtime operation security policy bindings have not been admitted")
    )(Consequence.success)
  }

  private[cncf] def runtimeExecutionProfileConfigurationC: Consequence[RuntimeExecutionProfileConfiguration] = synchronized {
    _runtime_execution_profile_configuration.fold[Consequence[RuntimeExecutionProfileConfiguration]](
      Consequence.configurationInvalid("runtime execution-profile bindings have not been admitted")
    )(Consequence.success)
  }

  private[cncf] def runtimeConfigurationBindingDiagnosticC: Consequence[String] = synchronized {
    _runtime_configuration_bindings.fold[Consequence[String]](
      Consequence.configurationInvalid("runtime configuration diagnostic bindings have not been admitted")
    )(bindings => ConfigurationBindingTrace.from(bindings).flatMap(CncfConfigurationBindingDiagnosticCodec.encode))
  }

  private[cncf] def _run_startup_import_c(cwd: Path, runtimeconfig: RuntimeConfig): Consequence[Unit] =
    runtimeStartupImportConfigurationC.flatMap { startup =>
      val resolver = new StartupImport.EntityCollectionResolver {
        override def entityCollection(collectionId: org.simplemodeling.model.datatype.EntityCollectionId):
            Option[org.goldenport.cncf.entity.runtime.EntityCollection[?]] = {
          val registered = _startup_event_domain_for_root(DataStore.CollectionId.EntityStore(collectionId)) match {
            case Some(domain) => components.filter(_.core.instanceId == domain.owner)
            case None => components
          }
          registered.iterator.flatMap(_.entitySpace.entityOption(collectionId)).nextOption()
        }

        override private[cncf] def withEntitySeedStoreC(collectionId: org.simplemodeling.model.datatype.EntityCollectionId)
          (use: => Consequence[Unit]): Consequence[Unit] = {
          val collection = DataStore.CollectionId.EntityStore(collectionId)
          _startup_event_domain_for_root(collection) match {
            case Some(domain) => _with_startup_event_domain_store_c(domain, collection) { store =>
              val space = runtimeconfig.dataStoreSpace
              val saved = space.captureBinding()
              space.bindDataStore(store)
              try use
              finally space.restoreBinding(saved)
            }
            case None => use
          }
        }
      }
      StartupImport._run_with_store_c(cwd, startup, runtimeconfig, resolver,
        (collection, use) =>
          _startup_event_domain_for_root(collection) match {
            case Some(domain) => _with_startup_event_domain_store_c(domain, collection)(use)
            case None =>
              _component_record_storage_declaration.toVector.flatMap(_.grants).find(_.collection == collection) match {
                case Some(grant) => _with_managed_datastore_lease_c { _ =>
                  _component_record_storage_binding._with_startup_store_c(
                    grant.componentId, grant.storeName, grant.collection)(use)
                }
                case None => runtimeconfig.dataStoreSpace.dataStore(collection).flatMap(use)
              }
          })
    }

  private def _startup_event_domain_for_root(collection: DataStore.CollectionId): Option[ComponentEventDomain] =
    componentEventDomains.find(_.roots.exists(_.collection == collection))

  private def _with_startup_event_domain_store_c(domain: ComponentEventDomain, collection: DataStore.CollectionId)
    (use: DataStore => Consequence[Unit]): Consequence[Unit] = {
    given ExecutionContext = ExecutionContext.create()
    components.filter(_.core.instanceId == domain.owner) match {
      case Vector(component) => _with_component_event_domain_c(component, Some(collection), preparinghost = true) { (_, store) =>
        _component_record_storage_declaration.toVector.flatMap(_.grants).find(_.collection == collection) match {
          case Some(grant) => _component_record_storage_binding._with_startup_store_c(
            grant.componentId, grant.storeName, grant.collection) { selected =>
              _check_component_event_resource_c(store, selected).flatMap(_ => use(store))
            }
          case None => use(store)
        }
      }
      case _ => Consequence.configurationInvalid("Component domain requires one registered instance")
    }
  }

  private def _web_execution_resolution_policy(
    bindings: ConfigurationBindingCollection[CncfConfigurationTarget]
  ): Consequence[WebExecutionResolutionPolicy] =
    for {
      locale <- bindings.value(CncfConfigurationParameterCatalog.webExecutionLocale)
      timezone <- bindings.value(CncfConfigurationParameterCatalog.webExecutionTimezone)
      dateformat <- bindings.value(CncfConfigurationParameterCatalog.webExecutionDateFormat)
      datetimeformat <- bindings.value(CncfConfigurationParameterCatalog.webExecutionDateTimeFormat)
      displayoverride <- bindings.value(CncfConfigurationParameterCatalog.webExecutionDisplayOverrideEnabled)
      httplanguage <- bindings.value(CncfConfigurationParameterCatalog.webExecutionHttpLanguageNegotiationEnabled)
      capabilities <- bindings.value(CncfConfigurationParameterCatalog.webExecutionPublicCapabilities)
    } yield WebExecutionResolutionPolicy(
      applicationLocale = locale,
      applicationTimezone = timezone,
      dateFormat = dateformat,
      dateTimeFormat = datetimeformat,
      displayOverrideEnabled = displayoverride.getOrElse(false),
      httpLanguageNegotiationEnabled = httplanguage.getOrElse(false),
      publicCapabilities = capabilities.getOrElse(Vector.empty)
    )

  private[cncf] def executionProfileForRuntimeConfigurationBindingsC(
    bindings: ConfigurationBindingCollection[CncfConfigurationTarget]
  ): Consequence[SubsystemExecutionProfile] =
    if (bindings == null)
      Consequence.configurationInvalid("runtime Subsystem configuration bindings are required")
    else
      bindings.binding(CncfConfigurationParameterCatalog.subsystemUserMode).flatMap {
        case Some(binding) => SubsystemUserMode.resolveRuntimeBindingForSubsystem(binding, this)
        case None => SubsystemUserMode.resolveRuntimeBindingAbsentForSubsystem(this)
      }.flatMap(x => executionProfileForUserModeC(x.mode))
  def executionProfileC: Consequence[SubsystemExecutionProfile] =
    subsystemUserModeC.flatMap(resolution => executionProfileForUserModeC(resolution.mode))

  private[cncf] def executionProfileForUserModeC(
    mode: SubsystemUserMode
  ): Consequence[SubsystemExecutionProfile] = {
    val authentication = _resolved_security_wiring.authentication
    mode match {
      case SubsystemUserMode.Standalone =>
        if (authentication.localSubject.nonEmpty)
          Consequence.success(SubsystemExecutionProfile.Fixed)
        else
          _controlled_test_execution_profile_c
      case SubsystemUserMode.MultiUser =>
        if (authentication.enabledProviders.nonEmpty)
          Consequence.success(SubsystemExecutionProfile.Authenticated)
        else
          Consequence.securityPermissionDenied(
            s"${SubsystemUserMode.CONFIGURATION_KEY}=multi-user requires authenticated-user wiring for the Subsystem."
          )
    }
  }

  private[cncf] def enableControlledTestExecution(): Subsystem = {
    _controlled_test_execution = true
    this
  }

  private[cncf] def controlledTestExecutionEnabled: Boolean = _controlled_test_execution

  def directComponentProvides(capability: String): Boolean =
    ComponentCapabilityId.parseC(capability).toOption.exists { expected =>
      _descriptor.flatMap { descriptor =>
        descriptor.implicitRootComponentName.flatMap { rootname =>
          descriptor.componentBindings
            .find(_.runtimeComponentName == rootname)
            .flatMap { rootbinding =>
              descriptor.componentDescriptorOverrides
                .find { component =>
                  GenericSubsystemDescriptor.runtimeComponentName(
                    component.componentName.orElse(component.name).getOrElse("")
                  ) == rootbinding.runtimeComponentName
                }
                .flatMap(_.componentStyleSnapshot)
            }
        }
      }.exists(_.effectiveCapabilities.exists(_.canonical == expected.canonical))
    }

  def mcpClientServerSetIds: Vector[McpServerSetId] =
    _mcp_client_runtime.toVector.flatMap(_.serverSetIds)
  def operationToolSetIds: Vector[OperationToolSetId] =
    _operation_tool_runtime.toVector.flatMap(_.toolSetIds)

  def serviceContainerRuntime(using context: ExecutionContext): Option[ServiceContainerRuntime] =
    _service_container_runtime.map(ServiceContainerRuntimeObservation.observed)

  def serviceContainerRuntimeC(
    serviceid: ServiceContainerId
  )(using context: ExecutionContext): Consequence[ServiceContainerRuntime] = synchronized {
    serviceContainerRuntime match {
      case Some(runtime) => Consequence.success(runtime)
      case None =>
        _runtime_configuration_bindings.fold[Consequence[Option[ServiceContainerRuntime]]](
          Consequence.configurationInvalid("runtime service-container bindings have not been admitted")
        )(ServiceContainerRuntimeConfiguration.createForRuntime).flatMap {
          case Some(runtime) =>
            installServiceContainerRuntimeC(runtime).map(_ => ServiceContainerRuntimeObservation.observed(runtime))
          case None => ServiceContainerDiagnostics.gatewayUnavailableC(serviceid)
        }
    }
  }

  private[cncf] def installServiceContainerRuntimeC(runtime: ServiceContainerRuntime): Consequence[Unit] = synchronized {
    _service_container_runtime match {
      case None =>
        _service_container_runtime = Some(runtime)
        Consequence.success(())
      case Some(current) if current.eq(runtime) =>
        Consequence.success(())
      case Some(_) =>
        Consequence.operationConflict("service-container runtime installation", Vector.empty)
    }
  }

  private[cncf] def activateCodexMcpClientRuntimeC(
    path: java.nio.file.Path
  )(using context: ExecutionContext): Consequence[Unit] = synchronized {
    _mcp_client_runtime match {
      case Some(_) =>
        Consequence.operationConflict("MCP client runtime activation", Vector.empty)
      case None =>
        val assemblyresult = for {
          configuration <- CodexMcpRuntimeConfiguration.loadC(path)
          source <- org.goldenport.record.io.RecordSourceLoader.load(configuration.definitionSource)
          assembly <- CodexMcpRuntimeAssembly.createC(source, configuration.policy)
        } yield assembly
        val installed: Consequence[CodexMcpRuntimeAssembly] = assemblyresult.flatMap { assembly =>
          _install_mcp_client_runtime_c(assembly, components) match {
            case Consequence.Success(_) => Consequence.success(assembly)
            case Consequence.Failure(conclusion) =>
              try assembly.close()
              catch { case _: Throwable => () }
              Consequence.Failure[CodexMcpRuntimeAssembly](conclusion)
          }
        }
        installed match {
          case Consequence.Success(assembly) =>
            _mcp_client_runtime = Some(assembly)
            Consequence.unit
          case Consequence.Failure(conclusion) =>
            Consequence.Failure[Unit](conclusion)
        }
    }
  }

  private[cncf] def activateOperationToolRuntimeC(
    path: java.nio.file.Path
  )(using context: ExecutionContext): Consequence[Unit] = synchronized {
    _operation_tool_runtime match {
      case Some(_) =>
        Consequence.operationConflict("Operation tool runtime activation", Vector.empty)
      case None =>
        val result = for {
          configuration <- OperationToolRuntimeConfiguration.loadC(path)
          runtime <- OperationToolRuntimeRegistry.createC(this, configuration.admissions)
          _ <- runtime.install(components)
        } yield runtime
        result match {
          case Consequence.Success(runtime) =>
            _operation_tool_runtime = Some(runtime)
            Consequence.unit
          case Consequence.Failure(conclusion) => Consequence.Failure[Unit](conclusion)
        }
    }
  }

  private var _shutdown_in_progress: Boolean = false
  private var _shutdown_result: Option[Consequence[Vector[ServiceContainerCleanupOutcome]]] = None
  private[cncf] def _shutdown_result_option: Option[Consequence[Vector[ServiceContainerCleanupOutcome]]] =
    synchronized { _shutdown_result }
  private var _component_class_loaders: Vector[java.net.URLClassLoader] = Vector.empty

  private[cncf] def registerComponentClassLoader(loader: java.net.URLClassLoader): Unit = synchronized {
    if (!_component_class_loaders.exists(_ eq loader))
      _component_class_loaders = _component_class_loaders :+ loader
  }

  private[cncf] def componentClassLoaderSnapshot: Vector[java.net.URLClassLoader] = synchronized {
    _component_class_loaders
  }

  private def _drain_component_class_loaders_c(): Consequence[Unit] = {
    val loaders = synchronized {
      val result = _component_class_loaders.reverse
      _component_class_loaders = Vector.empty
      result
    }
    val failures = loaders.flatMap { loader =>
      try {
        loader.close()
        None
      } catch {
        case e: Throwable => Some(org.goldenport.Conclusion.from(e))
      }
    }
    failures.reduceOption(_ ++ _) match {
      case Some(conclusion) => Consequence.Failure(conclusion)
      case None => Consequence.unit
    }
  }

  def shutdownC(): Consequence[Vector[ServiceContainerCleanupOutcome]] = {
    val owner = synchronized {
      _shutdown_result match {
        case Some(_) => false
        case None if _shutdown_in_progress => false
        case None =>
          _shutdown_in_progress = true
          true
      }
    }
    if (owner) {
      val result = _shutdown_owned_resources_c()
      synchronized {
        _shutdown_result = Some(result)
        _shutdown_in_progress = false
        notifyAll()
      }
      result
    } else
      _await_shutdown_c()
  }

  private def _shutdown_owned_resources_c(): Consequence[Vector[ServiceContainerCleanupOutcome]] = {
    val jobresult =
      try {
        _job_engine.quiesce()
        Consequence.success(())
      } catch {
        case e: Throwable => Consequence.Failure(org.goldenport.Conclusion.from(e))
      }
    val durableresult = synchronized { _durable_job_owner }.map(_._stop_c()).getOrElse(Consequence.unit)
    val serviceresult = _service_container_runtime
      .map(ServiceContainerRuntimeObservation.shutdownC)
      .getOrElse(Consequence.success(Vector.empty))
    val mcpresult = _mcp_client_runtime match {
      case Some(runtime) =>
        try {
          runtime.close()
          Consequence.unit
        } catch {
          case e: Throwable => Consequence.Failure(org.goldenport.Conclusion.from(e))
        }
      case None => Consequence.unit
    }
    val evaluationresult =
      try {
        _operation_evaluation_delivery_runtime.close()
        Consequence.unit
      } catch {
        case e: Throwable => Consequence.Failure(org.goldenport.Conclusion.from(e))
      }
    // A Subsystem owns its logical binding and its local workers, never the
    // SystemNode's physical pool.  Node finalization is performed by the
    // owning runtime adapter after this cleanup has released the binding.
    val bindingdrainresult = _datastore_binding.drainC(() => _job_engine.forceCancel())
    val jobterminalresult =
      try {
        _job_engine.forceCancel()
        Consequence.success(())
      } catch {
        case e: Throwable => Consequence.Failure(org.goldenport.Conclusion.from(e))
      }
    val bindingresult =
      try {
        _datastore_binding.release()
        Consequence.unit
      } catch {
        case e: Throwable => Consequence.Failure(org.goldenport.Conclusion.from(e))
      }
    val componentloaderresult = _drain_component_class_loaders_c()
    val failures = Vector(jobresult, durableresult, mcpresult, evaluationresult, serviceresult, bindingdrainresult, jobterminalresult, bindingresult, componentloaderresult).collect {
      case Consequence.Failure(conclusion) => conclusion
    }
    failures.reduceOption(_ ++ _) match {
      case Some(conclusion) => Consequence.Failure(conclusion)
      case None => serviceresult
    }
  }

  def shutdown(): Unit = {
    val _ = shutdownC()
  }

  private def _await_shutdown_c(): Consequence[Vector[ServiceContainerCleanupOutcome]] = synchronized {
    while (_shutdown_result.isEmpty)
      wait()
    _shutdown_result.get
  }

  def withDescriptor(descriptor: GenericSubsystemDescriptor): Subsystem = {
    _controlled_test_execution = false
    _descriptor = Some(descriptor)
    _resolved_security_wiring = ResolvedSecurityWiring.resolve(_descriptor, components)
    _ensure_user_notification_event_forwarding()
    this
  }

  def withAssemblyAdmissionReport(
    report: SubsystemAssemblyAdmission.Report
  ): Subsystem = {
    _assembly_admission_report = Some(report)
    this
  }

  def componentApiResolver: ComponentApiResolver =
    _component_api_resolver

  def spiInvoker: SpiInvoker =
    _spi_invoker

  def withComponentApiResolver(resolver: ComponentApiResolver): Subsystem = {
    _component_api_resolver = _component_api_resolver.merge(resolver)
    this
  }

  def setup(cf: ComponentFactory): Subsystem =
    _or_raise(setupC(cf))

  def setupC(cf: ComponentFactory): Consequence[Subsystem] = {
    _component_factory = cf
    cf.discoverC().flatMap(addC)
  }

  def add(comps: Seq[Component]): Subsystem =
    _or_raise(addC(comps))

  def addC(comps: Seq[Component]): Consequence[Subsystem] =
    _prepare_components_c(comps).map { injected =>
      _component_space = _component_space.add(injected)
      _rebuild_resolver()
      this
    }

  def add(bundle: Component.Bundle): Subsystem =
    add(bundle.participants)

  def add(component: Component): Subsystem =
    add(Vector(component))

  def upsert(comps: Seq[Component]): Subsystem =
    _or_raise(upsertC(comps))

  def upsertC(comps: Seq[Component]): Consequence[Subsystem] =
    _prepare_components_c(comps).map { injected =>
      _component_space = _component_space.upsert(injected)
      _rebuild_resolver()
      this
    }

  private def _prepare_components_c(
    comps: Seq[Component]
  ): Consequence[Vector[Component]] =
    _sequence(comps.toVector.map(_component_factory.bootstrapC)).flatMap { bootstrapped =>
      val injected = bootstrapped.map(x => _inject_context(x.componentId.name, x))
      injected.foreach(_bind_runtime_services)
      val mcpc = _mcp_client_runtime.fold(Consequence.unit) { runtime =>
        _install_mcp_client_runtime_c(runtime, injected)
      }
      mcpc.flatMap { _ =>
        _operation_tool_runtime.fold(Consequence.unit) { runtime =>
          runtime.install(injected)
        }
      }.map(_ => injected)
    }

  private def _sequence[A](values: Vector[Consequence[A]]): Consequence[Vector[A]] =
    values.foldLeft(Consequence.success(Vector.empty[A])) { (acc, value) =>
      acc.flatMap(xs => value.map(xs :+ _))
    }

  private def _or_raise[A](result: Consequence[A]): A =
    result match {
      case Consequence.Success(value) => value
      case Consequence.Failure(conclusion) =>
        throw conclusion.getException.getOrElse(new IllegalStateException(conclusion.display))
    }

  def registerEventReception(
    @deprecatedName("componentName", "0.5.1") componentname: String,
    reception: EventReception
  ): Subsystem = {
    _event_receptions.update(componentname, reception)
    this
  }

  // def addComponent(name: String, comp: Component): Subsystem = {
  //   val c = _inject_context(name, comp)
  //   _component_space = _component_space.add(c)
  //   this
  // }

  // TODO SubsystemContext extends ScopeContext
  private val _subsystem_scope_context: ScopeContext =
    scopeContext
      .map(ScopeContext.withOperationEvaluationCrossSinkPolicy(
        _,
        _operation_evaluation_cross_sink_policy
      ))
      .getOrElse {
        ScopeContext(
          kind = ScopeKind.Subsystem,
          name = name,
          parent = None,
          observabilitycontext = ExecutionContext.create().observability,
          operationevaluationcrosssinkpolicyoption =
            Some(_operation_evaluation_cross_sink_policy)
        )
      }

  private def _inject_context(name: String, comp: Component): Component = {
    val sc = Component.Context(
      name = name,
      parent = _subsystem_scope_context,
      comp,
      componentOrigin = comp.origin
    )
    comp.withScopeContext(sc)
  }

  private def _bind_runtime_services(component: Component): Unit = {
    val _ = component.withEventStore(_event_store)
    component.jobEngine match {
      case m: InMemoryJobEngine =>
        m.withEventStore(_event_store).withEventBus(_event_bus)
      case _ =>
        ()
    }
    component.eventReception.foreach(registerEventReception(component.componentId.name, _))
  }

  private def _install_mcp_client_runtime_c(
    runtime: CodexMcpRuntimeAssembly,
    targetcomponents: Seq[Component]
  ): Consequence[Unit] =
    runtime.installC(targetcomponents)

  // private val _components: Map[String, Component] =
  //   components.map { case (componentname, component) =>
  //     val sc = _subsystem_scope_context.createChildScope(
  //       ScopeKind.Component,
  //       componentname
  //     )
  //     component.withScopeContext(sc)
  //     componentname -> component
  //   }

  // private val _component_ids: Map[String, ComponentId] =
  //   _components.keys.map { name =>
  //     name -> _component_id(name)
  //   }.toMap

  // private val _component_instance_ids: Map[String, ComponentInstanceId] =
  //   _component_ids.map { case (name, id) =>
  //     name -> _component_instance_id(id)
  //   }

  // private val _component_space: ComponentSpace =
  //   new ComponentSpace(
  //     _component_instance_ids.map { case (name, id) =>
  //       id -> _components(name)
  //     },
  //     _component_ids.map { case (name, id) =>
  //       id -> _component_instance_ids(name)
  //     }
  //   )

  def components: Vector[Component] = _component_space.components

  def findComponent(name: String): Option[Component] =
    _component_space.find(NameLocator(name))

  def findComponent(componentId: ComponentId): Option[Component] =
    _component_space.find(ComponentIdLocator(componentId))

  def resolver: OperationResolver = _resolver

  def operationResolver: OperationResolver = _resolver

  def configurationValue(key: String): Option[org.goldenport.configuration.ConfigurationValue] =
    configuration.configuration.values.get(key)

  def configurationOrEmpty: org.goldenport.configuration.Configuration =
    configuration.configuration

  private def _rebuild_resolver(): Unit = {
    _resolver = OperationResolver.build(_component_space.components)
    _resolved_security_wiring = ResolvedSecurityWiring.resolve(_descriptor, _component_space.components)
    _ensure_user_notification_event_forwarding()
  }

  private def _ensure_user_notification_event_forwarding(): Unit =
    if (!_user_notification_forwarding_registered) {
      _event_bus.register(UserNotificationEventForwarder.subscription(this))
      _user_notification_forwarding_registered = true
    }

  def executeHttp(req: HttpRequest): HttpResponse =
    executeHttpWithMetadata(req).response

  private[cncf] def bindManagedApplicationDataStoreC(
    dataStoreSpace: org.goldenport.cncf.datastore.DataStoreSpace,
    environment: org.goldenport.cncf.datastore.ComponentDataStore.Environment,
    request: org.goldenport.cncf.datastore.ComponentDataStore.Request
  ): Consequence[Unit] =
    _with_managed_datastore_lease_c { lease =>
      dataStoreSpace.bindManagedApplicationDataStoreC(
        environment,
        request,
        _datastore_binding,
        lease,
        _system_node.hmacKey
      )
    }

  private[cncf] def resolveManagedComponentDataStoreC(
    environment: org.goldenport.cncf.datastore.ComponentDataStore.Environment,
    request: org.goldenport.cncf.datastore.ComponentDataStore.Request
  ): Consequence[org.goldenport.cncf.datastore.DataStore] =
    ComponentMutationArguments.verifyOutsideResolutionC.flatMap { _ =>
      Option(_active_datastore_lease.get()) match {
        case Some(lease) =>
          _datastore_binding.inheritLeaseC(lease).flatMap { inherited =>
            org.goldenport.cncf.datastore.ComponentDataStore
              .resolveManagedForDataStoreSpaceC(
                environment,
                request,
                _datastore_binding,
                inherited,
                _system_node.hmacKey
              )
              .flatMap(_.map(Consequence.success).getOrElse(
                Consequence.dataStoreUnavailable("component application datastore is unavailable")
              ))
          }
        case None =>
          Consequence.stateInvalid("managed component datastore access requires an active SystemNode lease")
      }
    }

  /** A provider operation owns this lease for the complete synchronous use,
    * independently of any dispatch on the caller or on this worker thread.
    */
  private[cncf] def withManagedNamedDataStoreC[A](
    environment: org.goldenport.cncf.datastore.ComponentDataStore.Environment,
    request: org.goldenport.cncf.datastore.ComponentDataStore.Request
  )(operation: org.goldenport.cncf.datastore.DataStore => Consequence[A]): Consequence[A] =
    ComponentMutationArguments.verifyOutsideResolutionC.flatMap { _ =>
      _datastore_binding.acquireLeaseC().flatMap { lease =>
        try {
          org.goldenport.cncf.datastore.ComponentDataStore
            .resolveManagedNamedC(environment, request, _datastore_binding, lease, _system_node.hmacKey)
            .flatMap {
              case Some(store) => operation(store)
              case None => Consequence.dataStoreUnavailable("Managed named component datastore is not configured")
            }
        } finally lease.release()
      }
    }

  /** Pure captured-grant checks precede resource resolution. No lease is opened
    * here: only a currently managed dispatch may obtain this narrow capability.
    */
  private[cncf] def bindComponentRecordStorageC(
    componentId: ComponentId, storeName: String,
    collection: org.goldenport.cncf.datastore.DataStore.CollectionId,
    entryId: org.goldenport.cncf.datastore.DataStore.StringEntryId,
    context: ExecutionContext
  ): Consequence[org.goldenport.cncf.datastore.ComponentRecordStorage] =
    _component_record_storage_binding.bindC(componentId, storeName, collection, entryId, context)

  /** Captured EventStore only; never opens a replacement dispatch lease. */
  private[cncf] def bindEventHistoryC(context: ExecutionContext):
      Consequence[org.goldenport.cncf.event.ManagedEventHistory] =
    _event_store_history_binding.bindC(context)

  /** Only the explicit trusted bootstrap installs infrastructure. The provider
    * borrows this same admitted lease; ordinary reads never initialize storage.
    */
  private[cncf] def _initialize_event_storage_c(
    environment: org.goldenport.cncf.datastore.ComponentDataStore.Environment
  )(using org.goldenport.cncf.context.ExecutionContext):
      Consequence[org.goldenport.cncf.event.EventCursorRecordV1] =
    _with_event_cursor_store_c(environment) { (declaration, store) => store match {
      case sql: org.goldenport.cncf.datastore.sql.SqlDataStore =>
        sql._initialize_event_storage_c(declaration)
      case _ => Consequence.configurationInvalid("EventStore installation requires borrowed managed SQLite")
    }}

  /** Trusted host entry point for stopping admitted legacy EventStore writers.
    * This only installs the durable fence; it does not migrate or activate a stream.
    */
  private[cncf] def fenceLegacyEventWritersC(
    environment: org.goldenport.cncf.datastore.ComponentDataStore.Environment,
    inventory: org.goldenport.cncf.event.ComponentEventStreamMigration.HostInventory
  )(using org.goldenport.cncf.context.ExecutionContext): Consequence[Unit] =
    _with_event_cursor_store_c(environment) { (declaration, store) => store match {
      case sql: org.goldenport.cncf.datastore.sql.SqlDataStore =>
        sql.fenceLegacyEventWritersC(declaration, inventory)
      case _ => Consequence.configurationInvalid("Legacy writer fencing requires borrowed managed SQLite")
    }}

  /** Resolve every target through its registered Component and require the same
    * managed SQLite resource before invoking the migration storage primitive.
    */
  private[cncf] def copyFencedLegacyEventsC(
    environment: org.goldenport.cncf.datastore.ComponentDataStore.Environment,
    inventory: org.goldenport.cncf.event.ComponentEventStreamMigration.HostInventory,
    owners: Vector[org.goldenport.cncf.component.ComponentInstanceId],
    roots: Map[org.goldenport.cncf.event.EventId, org.goldenport.cncf.event.ComponentEventStreamMigration.RootAttribution]
  )(using org.goldenport.cncf.context.ExecutionContext):
      Consequence[Vector[org.goldenport.cncf.event.ComponentEventStreamMigration.Partition]] =
    if (owners == null || owners.isEmpty || owners.contains(null) || owners.distinct.size != owners.size)
      Consequence.configurationInvalid("Migration requires distinct registered Component owners")
    else _with_event_cursor_store_c(environment) { (declaration, store) => store match {
      case source: org.goldenport.cncf.datastore.sql.SqlDataStore =>
        def resolve(remaining: Vector[org.goldenport.cncf.component.ComponentInstanceId],
            selected: Vector[ComponentEventDomain]):
            Consequence[Vector[org.goldenport.cncf.event.ComponentEventStreamMigration.Partition]] =
          remaining.headOption match {
            case None => source.copyFencedLegacyEventsC(declaration, inventory, selected, roots)
            case Some(owner) => components.filter(_.core.instanceId == owner) match {
              case Vector(component) => _with_component_event_domain_c(component, None, preparinghost = true) { (domain, target) =>
                if (target.managedResourceOption == source.managedResourceOption)
                  resolve(remaining.tail, selected :+ domain)
                else Consequence.configurationInvalid("Migration domains do not share the managed SQLite resource")
              }
              case _ => Consequence.configurationInvalid("Migration owner is not one registered Component")
            }
          }
        resolve(owners, Vector.empty)
      case _ => Consequence.configurationInvalid("Migration requires borrowed managed SQLite")
    }}

  private[cncf] def recoverFencedLegacyEventsC(
    environment: org.goldenport.cncf.datastore.ComponentDataStore.Environment,
    inventory: org.goldenport.cncf.event.ComponentEventStreamMigration.HostInventory,
    owners: Vector[org.goldenport.cncf.component.ComponentInstanceId],
    roots: Map[org.goldenport.cncf.event.EventId, org.goldenport.cncf.event.ComponentEventStreamMigration.RootAttribution]
  )(using org.goldenport.cncf.context.ExecutionContext): Consequence[Unit] =
    if (owners == null || owners.isEmpty || owners.contains(null) || owners.distinct.size != owners.size)
      Consequence.configurationInvalid("Recovery requires distinct registered Component owners")
    else _with_event_cursor_store_c(environment) { (declaration, store) => store match {
      case source: org.goldenport.cncf.datastore.sql.SqlDataStore =>
        def resolve(remaining: Vector[org.goldenport.cncf.component.ComponentInstanceId],
            selected: Vector[ComponentEventDomain]): Consequence[Unit] = remaining.headOption match {
          case None => source.recoverFencedLegacyEventsC(declaration, inventory, selected, roots)
          case Some(owner) => components.filter(_.core.instanceId == owner) match {
            case Vector(component) => _with_component_event_domain_c(component, None, preparinghost = true) { (domain, target) =>
              if (target.managedResourceOption == source.managedResourceOption)
                resolve(remaining.tail, selected :+ domain)
              else Consequence.configurationInvalid("Recovery domains do not share the managed SQLite resource")
            }
            case _ => Consequence.configurationInvalid("Recovery owner is not one registered Component")
          }
        }
        resolve(owners, Vector.empty)
      case _ => Consequence.configurationInvalid("Recovery requires borrowed managed SQLite")
    }}

  /** Captured domain declarations authorize infrastructure setup only. Runtime
    * mutation must separately verify the action's scoped provider identity.
    */
  private[cncf] def componentEventDomainStorageC(
    owner: org.goldenport.cncf.component.ComponentInstanceId,
    install: Boolean
  )(using context: org.goldenport.cncf.context.ExecutionContext):
      Consequence[org.goldenport.cncf.event.EventCursorRecordV1] = {
    components.filter(_.core.instanceId == owner) match {
      case Vector(component) =>
        _with_component_event_domain_c(component, None) { (domain, store) =>
          if (install) store.installComponentEventDomainC(domain)
          else store.reopenComponentEventDomainC(domain)
        }
      case _ => Consequence.configurationInvalid("Component domain requires one registered instance")
    }
  }

  /** After component assembly and before startup import or request dispatch. */
  private[cncf] def prepareConfiguredComponentEventDomainsC(runtimeconfig: RuntimeConfig): Consequence[Unit] = {
    given ExecutionContext = ExecutionContext.create()
    val streams = componentEventDomains.flatMap(_.infrastructureCollections)
    val reserved = streams.map(ComponentEventDomain.sqliteTableKey).toSet
    val registered = components.flatMap(_.entitySpace.entityCollectionIds.map(DataStore.CollectionId.EntityStore.apply))
    if (registered.exists(collection => reserved.contains(ComponentEventDomain.sqliteTableKey(collection))))
      Consequence.configurationInvalid("Component domain infrastructure aliases a registered Entity collection")
    else {
      _system_node.protectComponentEventInfrastructure(streams)
      runtimeconfig.dataStoreSpace.protectComponentEventInfrastructure(streams)
      componentEventDomains.foldLeft(Consequence.unit) { (previous, domain) =>
        previous.flatMap { _ =>
          components.filter(_.core.instanceId == domain.owner) match {
            case Vector(component) =>
              _with_component_event_domain_c(component, None, preparinghost = true) { (selected, store) =>
                _event_store_persistence_declaration match {
                  case None => store.prepareComponentEventDomainC(selected).map(_ => ())
                  case Some(_) =>
                    store.hasRevertedComponentDomainC(selected).flatMap {
                      case false => store.prepareComponentEventDomainC(selected).map(_ => ())
                      case true =>
                        val environment = ComponentDataStore.Environment(
                          ResolvedParameters.fromResolvedConfiguration(configuration), Some(configuration))
                        _with_event_cursor_store_c(environment) { (declaration, source) => source match {
                          case sql: SqlDataStore if sql.managedResourceOption == store.managedResourceOption =>
                            store.revertedComponentDomainC(selected, declaration).flatMap {
                              case true => Consequence.unit
                              case false => Consequence.stateConflict("Reverted Component domain changed during startup")
                            }
                          case _ => Consequence.configurationInvalid("Reverted Component domain has a different legacy resource")
                        }}
                    }
                }
              }
            case _ => Consequence.configurationInvalid("Component domain requires one registered instance")
          }
        }
      }
    }
  }

  private[cncf] def hasComponentEventDomain(component: Component, root: DataStore.CollectionId): Boolean =
    componentEventDomains.exists(d => d.owner == component.core.instanceId && d.roots.exists(_.collection == root))

  private[cncf] def withComponentAggregateWriterC[A](
    component: Component,
    root: DataStore.CollectionId,
    aggregate: String,
    command: String
  )(f: (Subsystem.ComponentAggregateWriterAdmission, ComponentEventDomain, SqlDataStore) => Consequence[A])
   (using ExecutionContext): Consequence[A] =
    root match {
      case DataStore.CollectionId.EntityStore(id) =>
        component._declared_component_aggregate_events_c(aggregate, command, id).flatMap { names =>
          _with_component_event_domain_c(component, Some(root)) { (domain, store) =>
            f(new Subsystem.ComponentAggregateWriterAdmission(store, domain, root, names), domain, store)
          }
        }
      case _ => Consequence.configurationInvalid("Component Aggregate commands require an exact Entity root")
    }

  /** A document issuer is admitted only for the registered component and the
    * exact source entry, for the duration of this borrowed writer callback.
    * The capability itself does not grant access to the source or document;
    * the issuer must authorize each operation in the transaction.
    */
  private[cncf] def withComponentDocumentWriterC[A](
    component: Component,
    source: org.simplemodeling.model.datatype.EntityId
  )(f: (Subsystem.ComponentDocumentWriterAdmission, ComponentEventDomain, SqlDataStore,
      DataStore.CollectionId, DataStore.EntryId) => Consequence[A])
   (using context: ExecutionContext): Consequence[A] = {
    if (component == null || source == null || source.collection == null || f == null)
      Consequence.argumentInvalid("Document issuance requires an exact Component and source")
    else {
      val root = DataStore.CollectionId.EntityStore(source.collection)
      context.entityStoreSpace.dataStoreEntryId(source).flatMap { entry =>
        _with_component_event_domain_c(component, Some(root)) { (domain, store) =>
          val admission = new Subsystem.ComponentDocumentWriterAdmission(store, domain, root, entry)
          try f(admission, domain, store, root, entry)
          finally admission.close()
        }
      }
    }
  }

  /** Borrow a verified collection for a read-only snapshot. The caller must
    * authorize the disclosure separately; this admission only binds the
    * storage resource and remains valid on this thread during the callback. */
  private[cncf] def withComponentCollectionSnapshotC[A](
    component: Component,
    root: DataStore.CollectionId
  )(f: (Subsystem.ComponentCollectionSnapshotAdmission, ComponentEventDomain, SqlDataStore) => Consequence[A])
   (using context: ExecutionContext): Consequence[A] = {
    if (component == null || root == null || f == null)
      Consequence.argumentInvalid("Snapshot requires an exact Component and Entity collection")
    else root match {
      case _: DataStore.CollectionId.EntityStore =>
        _with_component_event_domain_c(component, Some(root)) { (domain, store) =>
          val admission = new Subsystem.ComponentCollectionSnapshotAdmission(store, domain, root)
          try f(admission, domain, store)
          finally admission.close()
        }
      case _ => Consequence.configurationInvalid("Snapshot requires an exact Entity collection")
    }
  }

  private[cncf] def readComponentAggregateHistoryC(
    component: Component,
    root: org.simplemodeling.model.datatype.EntityId,
    names: Vector[String],
    limit: Int
  )(using context: ExecutionContext): Consequence[ManagedEventHistory.Snapshot] =
    if (root == null || root.collection == null)
      Consequence.argumentInvalid("Component history requires an exact root ID")
    else _with_component_event_domain_c(component, Some(DataStore.CollectionId.EntityStore(root.collection))) {
      (domain, store) =>
        val reader = new ManagedEventHistory(context,
          () => store.managedMultiGuardVerifiedViewC().map(_ => ()),
          query => store.readComponentAggregateHistoryRowsC(domain, query))
        context.entityStoreSpace.dataStoreEntryId(root).flatMap { entry =>
          reader.readC(ManagedEventHistory.Query(ComponentManagedMutation.historyNamespace(domain), entry.print, names, limit))
        }
    }

  private def _with_component_event_domain_c[A](
    component: Component,
    selectedRoot: Option[DataStore.CollectionId],
    preparinghost: Boolean = false
  )(f: (ComponentEventDomain, SqlDataStore) => Consequence[A])(using context: ExecutionContext): Consequence[A] = {
    val owner = component.core.instanceId
    val owners = components.filter(_.core.instanceId == owner)
    val domains = componentEventDomains.filter(_.owner == owner)
    (owners, domains) match {
      case (Vector(registered), Vector(domain))
          if (registered eq component) && selectedRoot.forall(id => domain.roots.exists(_.collection == id)) =>
        val bindings = domain.roots.flatMap { root => root.collection match {
          case DataStore.CollectionId.EntityStore(id) =>
            component.entitySpace.entityOption(id)
              .filter(collection => !preparinghost ||
                collection.descriptor.plan.concurrencyPolicy == EntityConcurrencyPolicy.Optimistic)
              .flatMap(_.descriptor.revisionBinding).map(root.collection -> _)
          case _ => None
        }}
        for {
          _ <- domain.admitC(owner, bindings.toMap)
          result <- _with_managed_datastore_lease_c { _ =>
            val params = if (preparinghost) ResolvedParameters.fromResolvedConfiguration(configuration)
              else context.runtime.resolvedParameters
            val environment = ComponentDataStore.componentEnvironment(Some(component), params)
            val domainenvironment = if (preparinghost)
              ComponentDataStore.Environment(params, Some(configuration))
            else environment
            val request = ComponentDataStore.Request.forComponent(owner.componentId, domain.storeName)
            resolveManagedComponentDataStoreC(domainenvironment, request).flatMap {
              case sql: SqlDataStore =>
                for {
                  _ <- if (preparinghost) {
                    val application = ComponentDataStore.Request.forComponent(owner.componentId, "application")
                    for {
                      configured <- resolveManagedComponentDataStoreC(environment, request)
                      _ <- _check_component_event_resource_c(sql, configured)
                      rootstore <- resolveManagedComponentDataStoreC(environment, application)
                      _ <- _check_component_event_resource_c(sql, rootstore)
                    } yield ()
                  } else selectedRoot.fold(Consequence.unit) { id =>
                    context.dataStoreSpace.dataStore(id).flatMap(_check_component_event_resource_c(sql, _))
                  }
                  verified <- sql.managedMultiGuardVerifiedViewC()
                  value <- f(domain, verified)
                } yield value
              case _ => Consequence.configurationInvalid("Component domain requires borrowed managed SQLite")
            }
          }
        } yield result
      case _ => Consequence.configurationInvalid("Component domain requires its captured declaration, exact instance and admitted root")
    }
  }

  private def _check_component_event_resource_c(domain: SqlDataStore, actual: DataStore): Consequence[Unit] =
    actual match {
      case sql: SqlDataStore if domain.managedResourceOption.exists(resource =>
        sql.managedResourceOption.exists(_ eq resource)) =>
        sql.managedMultiGuardVerifiedViewC().map(_ => ())
      case _ => Consequence.configurationInvalid("Component Aggregate and event domain require the same managed SQLite resource")
    }

  /** Explicit trusted bootstrap only. Duplicate Create fails; never reset/upsert. */
  private[cncf] def initializeEventCursorC(
    environment: org.goldenport.cncf.datastore.ComponentDataStore.Environment
  )(using org.goldenport.cncf.context.ExecutionContext):
      Consequence[org.goldenport.cncf.event.EventCursorRecordV1] =
    _with_event_cursor_store_c(environment) { (declaration, store) =>
      store.load(declaration.cursorCollection, declaration.cursorEntryId).flatMap {
        case Some(_) => Consequence.stateConflict("Event cursor already exists; initialization cannot reset it")
        case None => store.create(declaration.cursorCollection, declaration.cursorEntryId,
          org.goldenport.cncf.event.EventCursorRecordV1.initial.toRecord)
          .flatMap(_ => _load_event_cursor_c(declaration, store).recoverWith { _ =>
            org.goldenport.cncf.datastore.DataStoreConditionalTransitionFailure.transactionIndeterminate(
              "Created Event cursor authoritative readback is uncertain")
          })
      }
    }

  /** Normal progression never initializes missing storage. */
  private[cncf] def loadEventCursorC(
    environment: org.goldenport.cncf.datastore.ComponentDataStore.Environment
  )(using org.goldenport.cncf.context.ExecutionContext):
      Consequence[org.goldenport.cncf.event.EventCursorRecordV1] =
    _with_event_cursor_store_c(environment)(_load_event_cursor_c)

  private def _with_event_cursor_store_c[A](
    environment: org.goldenport.cncf.datastore.ComponentDataStore.Environment
  )(f: (org.goldenport.cncf.event.EventStorePersistenceDeclaration,
      org.goldenport.cncf.datastore.DataStore) => Consequence[A]): Consequence[A] =
    _event_store_persistence_declaration match {
      case None => Consequence.configurationInvalid("Subsystem has no EventStore persistence declaration")
      case Some(declaration) => _with_managed_datastore_lease_c { _ =>
        resolveManagedComponentDataStoreC(environment, declaration.serviceRequest).flatMap {
          case sql: org.goldenport.cncf.datastore.sql.SqlDataStore if sql.managedResourceOption.isDefined =>
            // Reuse the verified view admission to require borrowed managed SQLite.
            sql.managedMultiGuardVerifiedViewC().flatMap(store => f(declaration, store))
          case _ => Consequence.configurationInvalid("Event cursor requires borrowed managed SQLite")
        }
      }
    }

  private def _load_event_cursor_c(
    declaration: org.goldenport.cncf.event.EventStorePersistenceDeclaration,
    store: org.goldenport.cncf.datastore.DataStore
  )(using org.goldenport.cncf.context.ExecutionContext):
      Consequence[org.goldenport.cncf.event.EventCursorRecordV1] =
    store.load(declaration.cursorCollection, declaration.cursorEntryId).flatMap {
      case Some(record) if record.fields.count(_.key == "id") == 1 &&
          record.getString("id").contains(declaration.cursorEntryId.print) =>
        org.goldenport.cncf.event.EventCursorRecordV1.decodeC(
          org.goldenport.record.Record(record.fields.filterNot(_.key == "id")))
      case _ => Consequence.stateConflict("Declared Event cursor is missing or has a different physical identity")
    }

  /** Trusted Workflow assembly borrows one admitted view for the active lease.
    * The declaration is captured at Subsystem construction, never from a plan.
    */
  private[cncf] def withWorkflowMultiGuardSpaceC[A](
    componentId: org.goldenport.cncf.component.ComponentId,
    environment: org.goldenport.cncf.datastore.ComponentDataStore.Environment
  )(f: org.goldenport.cncf.datastore.DataStoreSpace => Consequence[A]): Consequence[A] =
    _with_workflow_multi_guard_space_c(componentId, environment, false)(f)

  /** Explicit internal verified path; ordinary component datastore views and
    * the raw multi-guard path remain unchanged.
    */
  private[cncf] def withWorkflowVerifiedMultiGuardSpaceC[A](
    componentId: org.goldenport.cncf.component.ComponentId,
    environment: org.goldenport.cncf.datastore.ComponentDataStore.Environment
  )(f: org.goldenport.cncf.datastore.DataStoreSpace => Consequence[A]): Consequence[A] =
    _with_workflow_multi_guard_space_c(componentId, environment, true)(f)

  /** Pure admission against captured host authority, before provider access. */
  private[cncf] def admitWorkflowStorageC(
    componentId: ComponentId,
    storeName: String,
    instances: DataStore.CollectionId,
    continuations: DataStore.CollectionId
  ): Consequence[Unit] =
    _event_store_persistence_declaration match {
      case None => Consequence.configurationInvalid("Subsystem has no EventStore persistence declaration")
      case Some(declaration) => declaration.grantC(componentId).flatMap { grant =>
        if (storeName == grant.storeName && instances == grant.rootCollection &&
            continuations == grant.continuationCollection) Consequence.unit
        else Consequence.configurationInvalid("Workflow storage differs from its captured host grant")
      }
    }

  private def _with_workflow_multi_guard_space_c[A](
    componentId: org.goldenport.cncf.component.ComponentId,
    environment: org.goldenport.cncf.datastore.ComponentDataStore.Environment,
    verified: Boolean
  )(f: org.goldenport.cncf.datastore.DataStoreSpace => Consequence[A]): Consequence[A] =
    _event_store_persistence_declaration match {
      case None => Consequence.configurationInvalid("Subsystem has no EventStore persistence declaration")
      case Some(declaration) =>
        for {
          grant <- declaration.grantC(componentId)
          basepolicy <- declaration.policyC(grant)
          policy <- if (verified)
            _workflow_verified_record_policy_c(basepolicy, componentId, grant.storeName)
            else Consequence.success(basepolicy)
          result <- _with_managed_datastore_lease_c { lease =>
            for {
              workflowStore <- resolveManagedComponentDataStoreC(environment, grant.request)
              eventStore <- resolveManagedComponentDataStoreC(environment, declaration.serviceRequest)
              _ <- (workflowStore, eventStore) match {
                case (left: org.goldenport.cncf.datastore.sql.SqlDataStore,
                      right: org.goldenport.cncf.datastore.sql.SqlDataStore)
                    if left.managedResourceOption.exists(resource =>
                      right.managedResourceOption.exists(_ eq resource)) => Consequence.unit
                case _ => Consequence.configurationInvalid("Workflow and EventStore require one shared managed datastore resource")
              }
              provider <- if (!verified) Consequence.success(workflowStore)
                else workflowStore match {
                  case sql: org.goldenport.cncf.datastore.sql.SqlDataStore => sql.managedMultiGuardVerifiedViewC()
                  case _ => Consequence.configurationInvalid("Verified Workflow requires managed SQLite")
                }
              readPolicy <- org.goldenport.cncf.datastore.DataStoreObservationPolicy.createC(
                org.goldenport.cncf.datastore.DataStoreObservationTarget(
                  declaration.cursorCollection, declaration.cursorEntryId),
                declaration.eventCollection, declaration.deliveryIndexCollection)
              space <- org.goldenport.cncf.datastore.DataStoreSpace
                .multiGuardHostViewC(policy, provider, lease, if (verified) Some(readPolicy) else None,
                  if (verified) Some(_event_store) else None)
              value <- f(space)
            } yield value
          }
        } yield result
    }

  /** Captured declarations add Create collections, not guards or runtime
    * authority. Admission is pure and precedes resolution of the shared pool.
    */
  private def _workflow_verified_record_policy_c(
    basepolicy: org.goldenport.cncf.datastore.DataStoreConditionalMultiGuardHostPolicy,
    componentid: ComponentId,
    storename: String
  ): Consequence[org.goldenport.cncf.datastore.DataStoreConditionalMultiGuardHostPolicy] =
    _component_record_storage_declaration match {
      case None => Consequence.success(basepolicy)
      case Some(declaration) =>
        declaration.validateReservedC(_component_record_reserved_collections).flatMap { _ =>
          val collections = declaration.grants.collect {
            case grant if grant.componentId == componentid && grant.storeName == storename => grant.collection
          }
          if (collections.isEmpty) Consequence.success(basepolicy)
          else org.goldenport.cncf.datastore.DataStoreConditionalMultiGuardHostPolicy.create(
            basepolicy.workflowOwner, basepolicy.rootCollection, basepolicy.successorCollection,
            basepolicy.guardBindings, basepolicy.sideCreateCollections ++ collections, basepolicy.guardTargets)
        }
    }

  private[cncf] def _with_managed_datastore_lease_c[A](
    f: SystemNodeResourceLease => Consequence[A]
  ): Consequence[A] =
    ComponentMutationArguments.verifyOutsideResolutionC.flatMap { _ =>
      Option(_active_datastore_lease.get()) match {
        case Some(lease) =>
          _datastore_binding.inheritLeaseC(lease).flatMap(f)
        case None =>
          _datastore_binding.acquireLeaseC().flatMap { lease =>
            _active_datastore_lease.set(lease)
            try {
              f(lease)
            } finally {
              _active_datastore_lease.remove()
              lease.release()
            }
          }
      }
    }

  def executeHttpWithMetadata(req: HttpRequest): HttpExecutionResult = {
    executeHttpWithExecutionResponse(req).toLegacy
  }

  def executeHttpWithExecutionResponse(
    req: HttpRequest
  ): HttpExecutionEnvelope = {
    _resolve_route(req) match {
      case Some((component, service, operation)) =>
        _execute_http_with_execution_response(component, service, operation, req)
      case None =>
        HttpExecutionEnvelope(_not_found(), RuntimeContext.ExecutionMetadata.empty, None)
    }
  }

  def execute(request: Request): Consequence[Response] = {
    executeResponseWithMetadata(request).map(_.response)
  }

  def executeResponseWithMetadata(request: Request): Consequence[FormattedExecutionResult] = {
    executeResponseWithExecutionResponse(request).map(_.toLegacy)
  }

  def executeResponseWithExecutionResponse(
    request: Request
  ): Consequence[FormattedExecutionEnvelope] = {
    val outcome = _execute_standard(request, None, Origin.Canonical, checkedoutput = true)
    val formatted = outcome.result.flatMap { response =>
      val prepared = outcome.checkedoutput match {
        case Subsystem.CheckedOutput.Enabled(scope) =>
          scope.prepareC(response, outcome.metadata, outcome.executionresponse)
        case Subsystem.CheckedOutput.EnabledRejected(failure) => failure.map(_ => Response.Void())
        case Subsystem.CheckedOutput.Disabled =>
          Consequence.success(_to_response(request, response, outcome.metadata, outcome.executionresponse))
      }
      prepared.map(FormattedExecutionEnvelope(_, outcome.metadata, outcome.executionresponse))
    }
    outcome.checkedoutput match {
      case Subsystem.CheckedOutput.Disabled => formatted
      case Subsystem.CheckedOutput.Enabled(scope) => formatted.recoverWithReplacingConclusion { _ =>
        // This finite representation is checked exactly once. A typed failure remains
        // nonzero even if it fits; no success JSON or second component call is invented.
        scope.prepareC(OperationResponse.RecordResponse(Record.data("code" -> "checked-output-failed",
          "message" -> "Checked operation output is unavailable")), outcome.metadata, outcome.executionresponse)
        Consequence.operationInvalid("checked-output-failed")
      }
      case Subsystem.CheckedOutput.EnabledRejected(_) =>
        formatted.recoverWithReplacingConclusion(_ => Consequence.operationInvalid("checked-output-admission-rejected"))
    }
  }

  def executeOperationResponse(request: Request): Consequence[OperationResponse] = {
    executeWithExecutionResponse(request).map(_.response)
  }

  /** Executes an admitted component call without replacing the caller's execution context. */
  def executeOperationResponseInContext(
    request: Request,
    executioncontext: ExecutionContext
  ): Consequence[OperationResponse] =
    _execute_operation_response_in_context(request, executioncontext)

  /**
   * Executes an admitted component call as a synchronous child invocation.
   * Security, runtime configuration, and observability remain inherited, while
   * the caller's active job task is not reused as the child command's task.
   */
  def executeOperationResponseInChildContext(
    request: Request,
    executioncontext: ExecutionContext
  ): Consequence[OperationResponse] =
    _execute_operation_response_in_context(
      request,
      ExecutionContext.withJobContext(executioncontext, org.goldenport.cncf.job.JobContext.empty)
    )

  /** Dispatch a CAR-admitted Display source through the owning component's Query route. */
  private[cncf] def _execute_display_query_c(
    component: Component,
    service: ServiceDefinition,
    operation: OperationDefinition,
    property: Property
  )(using context: ExecutionContext): Consequence[OperationResponse] = {
    val registered = component.subsystem.contains(this) && components.exists(_ eq component) &&
      component.protocol.services.services.exists(_ eq service) &&
      service.operations.operations.exists(_ eq operation)
    if (!registered)
      Consequence.operationNotFound("Display source Query")
    else {
      val request = Request.of(component = component.componentId.name, service = service.name,
        operation = operation.name, properties = List(property))
      val child = ExecutionContext.withJobContext(context, org.goldenport.cncf.job.JobContext.empty)
      _prepare_filebundle_parameters(operation, request).flatMap { normalized =>
        _execute_resolved_operation((component, service, operation), normalized, child, queryonly = true)
      }
    }
  }

  /** Executes a framework-admitted in-process call with the caller's existing context. */
  private[cncf] def executeOperationResponse(
    request: Request,
    executioncontext: ExecutionContext
  ): Consequence[OperationResponse] =
    _execute_operation_response_in_context(request, executioncontext)

  private def _execute_operation_response_in_context(
    request: Request,
    executioncontext: ExecutionContext
  ): Consequence[OperationResponse] = {
    val result = for {
      route <- _resolve_route(request) match {
        case Some(value) => Consequence.success(value)
        case None => Consequence.operationNotFound("operation route")
      }
      normalized <- _prepare_filebundle_parameters(route._3, request)
      response <- _execute_resolved_operation(route, normalized, executioncontext)
    } yield response
    _observe_execute_failure(request, result, executioncontext = Some(executioncontext))
    result
  }

  def executeWithMetadata(request: Request): Consequence[ExecutionResult] = {
    executeWithExecutionResponse(request).map(_.toLegacy)
  }

  def executeWithMetadata(
    request: Request,
    @deprecatedName("httpRequest", "0.5.1") httprequest: HttpRequest
  ): Consequence[ExecutionResult] =
    executeWithExecutionResponse(request, httprequest).map(_.toLegacy)

  def executeWithExecutionResponse(
    request: Request
  ): Consequence[ExecutionEnvelope] =
    _execute_with_execution_response(request, None)

  def executeWithExecutionResponse(
    request: Request,
    httpRequest: HttpRequest
  ): Consequence[ExecutionEnvelope] =
    _execute_with_execution_response(request, Some(httpRequest))

  def executeQueryOnlyWithMetadata(
    request: Request
  )(using executioncontext: ExecutionContext): Consequence[ExecutionResult] = {
    _execute_query_only_with_metadata(request, None)
  }

  private def _execute_with_execution_response(
    request: Request,
    httprequest: Option[HttpRequest],
    origin: Origin = Origin.Canonical
  ): Consequence[ExecutionEnvelope] = {
    val outcome = _execute_standard(request, httprequest, origin)
    val projected = outcome.result.map(response => ExecutionEnvelope(response, outcome.metadata, outcome.executionresponse))
    httprequest match {
      case Some(_) => projected.recover { conclusion =>
        ExecutionEnvelope(OperationResponse.Http(_failure_response(conclusion, httprequest, outcome.route, Some(request))),
          outcome.metadata, outcome.executionresponse)
      }
      case None => projected
    }
  }

  private def _execute_standard(
    request: Request,
    httprequest: Option[HttpRequest],
    origin: Origin,
    checkedoutput: Boolean = false
  ): Subsystem.ExecutionOutcome = {
    val requestwithhttpproperties =
      httprequest
        .map(req => _with_framework_properties(request, req))
        .getOrElse(request)
    var lastexecutionmetadata = RuntimeContext.ExecutionMetadata.empty
    var lastexecutionresponse = Option.empty[RuntimeContext.ExecutionResponseMetadata]
    var lastcontext = Option.empty[ExecutionContext]
    var lastroute = Option.empty[(Component, ServiceDefinition, OperationDefinition)]
    var outputscope: Subsystem.CheckedOutput = Subsystem.CheckedOutput.Disabled
    def captureoutput(context: ExecutionContext): Consequence[ExecutionContext] = {
      lastcontext = Some(context)
      if (!checkedoutput) ExecutionContext.withCheckedDataJsonScopeC(context, None)
      else {
        val enabled = context.resolvedParameters.get(CncfConfigurationParameterCatalog.OUTPUT_RESOURCE_PREFLIGHT_KEY)
          .map(p => CncfConfigurationParameterCatalog.outputResourcePreflight.codec.decode(p.value))
          .getOrElse(Consequence.success(false))
        enabled.flatMap {
          case false => ExecutionContext.withCheckedDataJsonScopeC(context, None)
          case true if context.framework.inlineCallTree =>
            Consequence.operationInvalid("checked-output-selection-unsupported")
          case true => for {
            selection <- OperationResponseFormatter.selectDataJsonC(requestwithhttpproperties,
              _http_run_mode, context.resolvedParameters)
            resource <- context.resourceTextPreflightScopeC
            scope = ExecutionContext.CheckedDataJsonScope(requestwithhttpproperties, _http_run_mode,
              context.runtime.context, selection, resource, System.lineSeparator())
            admitted <- ExecutionContext.withCheckedDataJsonScopeC(context, Some(scope))
          } yield {
            outputscope = Subsystem.CheckedOutput.Enabled(scope)
            lastcontext = Some(admitted)
            admitted
          }
        }.recoverWithReplacingConclusion { _ =>
          val failure = Consequence.operationInvalid[Unit]("checked-output-admission-rejected")
          outputscope = Subsystem.CheckedOutput.EnabledRejected(failure)
          failure.flatMap(_ => Consequence.success(context))
        }
      }
    }
    val r: Consequence[OperationResponse] = for {
      route <- _resolve_route(requestwithhttpproperties) match {
        case Some(r) =>
          Consequence.success(r)
        case None =>
          Consequence.operationNotFound("operation route")
      }
      _ = { lastroute = Some(route) }
      normalizedrequest <- _prepare_filebundle_parameters(route._3, requestwithhttpproperties)
      profile <- executionProfileC
      response <- {
        val (component, _, _) = route
        val attributes = _request_security_attributes(normalizedrequest, route._3)
        val accesspolicy = component.operationDefinitions
          .find(x => _normalize_operation_name(x.name) == _normalize_operation_name(route._3.name))
          .flatMap(_.access.map(_.policy))
        val ingress =
          if (_is_explicit_anonymous_capable_access_policy(accesspolicy))
            IngressSecurityResolver.resolve(component.logic.executionContext(), attributes)
          else
            IngressSecurityResolver.resolve(
              profile,
              component.logic.executionContext(),
              attributes
            )
        ingress.flatMap { security =>
          httprequest.foreach(request =>
            org.goldenport.cncf.security.SecurityAuthenticationProvenance.inheritCredentialTransports(
              request, security.executionContext.security))
          val executioncontext =
            _with_http_runtime_parameters(security.executionContext, httprequest)
          lastcontext = Some(executioncontext)
          _execute_resolved_operation(route, normalizedrequest, executioncontext,
            presentationorigin = origin, presentationhttp = httprequest,
            beforeinvoke = captureoutput).map { result =>
            lastexecutionmetadata = _execution_metadata(lastcontext.getOrElse(executioncontext))
            lastexecutionresponse = ExecutionContext.currentExecutionResponse(lastcontext.getOrElse(executioncontext))
            result
          }.recoverWith { conclusion =>
            lastexecutionmetadata = _execution_metadata(lastcontext.getOrElse(executioncontext))
            lastexecutionresponse = ExecutionContext.currentExecutionResponse(lastcontext.getOrElse(executioncontext))
            Consequence.Failure(conclusion)
          }
        }
      }
    } yield response
    _observe_execute_failure(requestwithhttpproperties, r, httprequest, lastroute, lastcontext)
    Subsystem.ExecutionOutcome(r, lastexecutionmetadata, lastexecutionresponse, lastroute, outputscope)
  }

  private def _execute_resolved_operation(
    route: (Component, ServiceDefinition, OperationDefinition),
    request: Request,
    executioncontext: ExecutionContext,
    queryonly: Boolean = false,
    presentationorigin: Origin = Origin.Canonical,
    presentationhttp: Option[HttpRequest] = None,
    beforeinvoke: ExecutionContext => Consequence[ExecutionContext] = context =>
      ExecutionContext.withCheckedDataJsonScopeC(context, None)
  ): Consequence[OperationResponse] = {
    _with_managed_datastore_lease_c { _ =>
      val (component, _, _) = route
      val domainrequest = _domain_request(request, presentationorigin)
      given ExecutionContext = executioncontext
      _authorize_operation(route, executioncontext).flatMap { _ =>
        _restore_presentation_context(route, request, executioncontext, presentationorigin, presentationhttp).flatMap { restoredcontext =>
        if (executioncontext.operationEvaluation.invocation.isEmpty) {
          executioncontext.runtime.clearExecutionMetadata()
          if (executioncontext.scope.kind != ScopeKind.Action)
            ExecutionContext.clearExecutionResponse(executioncontext)
        }
        val preparedcontext = _prepare_operation_evaluation_context(route, restoredcontext)
        val attemptcapture = _operation_evaluation_attempt_capture(route)
        val operationdomainrequest = _operation_business_request(route, domainrequest)
        val admittedcontext = _resolve_operation_evaluation_admission(route, preparedcontext)
        val result = admittedcontext.flatMap { activecontext => beforeinvoke(activecontext).flatMap { actioncontext =>
          val operationrequest = component.logic.makeOperationRequest(operationdomainrequest)
          _observe_operation_request_validation_failure(
            route,
            operationdomainrequest,
            operationrequest,
            actioncontext
          )
          operationrequest.flatMap {
            case action: QueryAction =>
              component.logic._execute_action(
                action,
                actioncontext,
                _operation_evaluation_task_decorator(route, domainrequest, attemptcapture)
              )
            case action: Action if !queryonly =>
              component.logic._execute_action(
                action,
                actioncontext,
                _operation_evaluation_task_decorator(route, domainrequest, attemptcapture)
              )
            case action: Action =>
              Consequence.operationInvalid(s"CompositeQuery accepts only Query operations: ${action.request.name}")
            case _ =>
              Consequence.argumentInvalid("OperationRequest must be Action")
          }
        }}
        result match {
          case Consequence.Failure(conclusion) =>
            attemptcapture._record_admission_failure(conclusion, preparedcontext)
          case Consequence.Success(_) =>
            ()
        }
        result
        }
      }
    }
  }

  private def _restore_presentation_context(
    route: (Component, ServiceDefinition, OperationDefinition),
    request: Request,
    context: ExecutionContext,
    origin: Origin = Origin.Canonical,
    httprequest: Option[HttpRequest] = None
  ): Consequence[ExecutionContext] =
    PresentationContextIngress._extract_c(request, httprequest, origin)
      .flatMap(candidate => PresentationContextRuntime.restoreC(route._1.instanceId, candidate, context))

  private def _prepare_operation_evaluation_context(
    route: (Component, ServiceDefinition, OperationDefinition),
    context: ExecutionContext
  ): ExecutionContext = {
    ExecutionContext
      .prepareOperationEvaluation(context, _operation_evaluation_identity(route))
      .toOption
      .getOrElse(context)
  }

  private def _resolve_operation_evaluation_admission(
    route: (Component, ServiceDefinition, OperationDefinition),
    context: ExecutionContext
  ): Consequence[ExecutionContext] =
    _operation_evaluation_declaration(route) match {
      case None =>
        Consequence.success(context)
      case Some(declaration) =>
        val operation = _operation_evaluation_identity(route)
        val request = OperationEvaluationAdmissionRequest(operation, declaration)
        given ExecutionContext = context
        Consequence.run(
          context.cncfCore.scope.operationEvaluationResolver.resolve(request)
        ) match {
          case Consequence.Failure(conclusion) =>
            _operation_evaluation_admission_failure(operation, conclusion, context)
          case Consequence.Success(admitted: OperationEvaluationAdmission.Admitted) =>
            _validate_operation_evaluation_admission(declaration, admitted).flatMap { _ =>
              ExecutionContext.admitOperationEvaluation(
                context,
                admitted.corpus,
                admitted.experiment,
                admitted.assignment
              ).map { activecontext =>
                context.runtime.noteOperationEvaluationAdmission(
                  OperationEvaluationAdmissionDiagnostic.admitted(operation)
                )
                activecontext
              }
            }.recoverWith { conclusion =>
              _operation_evaluation_admission_failure(operation, conclusion, context)
            }
          case Consequence.Success(OperationEvaluationAdmission.Unavailable(rawlimitations)) =>
            val limitations =
              if (rawlimitations.nonEmpty) rawlimitations
              else Vector(OperationEvaluationLimitation(OperationEvaluationLimitationKind.Unavailable))
            if (_operation_evaluation_admission_required(declaration))
              OperationEvaluationAdmissionDiagnostic.rejectedC(operation, limitations) match {
                case Consequence.Failure(conclusion) =>
                  _operation_evaluation_admission_failure(operation, conclusion, context)
                case Consequence.Success(diagnostic) =>
                  context.runtime.noteOperationEvaluationAdmission(diagnostic)
                  Consequence.serviceUnavailable("required operation evaluation admission is unavailable")
              }
            else
              OperationEvaluationAdmissionDiagnostic.unavailableC(operation, limitations) match {
                case Consequence.Failure(conclusion) =>
                  _operation_evaluation_admission_failure(operation, conclusion, context)
                case Consequence.Success(diagnostic) =>
                  context.runtime.noteOperationEvaluationAdmission(diagnostic)
                  Consequence.success(context)
              }
        }
    }

  private def _operation_evaluation_admission_failure(
    operation: OperationEvaluationOperationIdentity,
    conclusion: org.goldenport.Conclusion,
    context: ExecutionContext
  ): Consequence[ExecutionContext] = {
    context.runtime.noteOperationEvaluationAdmission(
      OperationEvaluationAdmissionDiagnostic.failed(operation, conclusion)
    )
    Consequence.Failure(conclusion)
  }

  private def _validate_operation_evaluation_admission(
    declaration: CmlOperationEvaluationDeclaration,
    admission: OperationEvaluationAdmission.Admitted
  ): Consequence[Unit] = {
    val emptyadmission =
      admission.corpus.isEmpty && admission.experiment.isEmpty && admission.assignment.isEmpty
    val undeclaredcorpus = declaration.corpus.isEmpty && admission.corpus.nonEmpty
    val undeclaredexperiment =
      declaration.experiment.isEmpty && (admission.experiment.nonEmpty || admission.assignment.nonEmpty)
    val incompletexperiment = admission.experiment.nonEmpty != admission.assignment.nonEmpty
    val missingrequiredcorpus =
      declaration.corpus.exists(_.admission == EvaluationAdmissionRequirement.Required) &&
        admission.corpus.isEmpty
    val missingrequiredexperiment =
      declaration.experiment.exists(_.admission == EvaluationAdmissionRequirement.Required) &&
        (admission.experiment.isEmpty || admission.assignment.isEmpty)
    if (emptyadmission)
      Consequence.stateInvalid("operation evaluation resolver returned an empty admission")
    else if (undeclaredcorpus)
      Consequence.stateInvalid("operation evaluation resolver returned undeclared Corpus membership")
    else if (undeclaredexperiment)
      Consequence.stateInvalid("operation evaluation resolver returned undeclared Experiment assignment")
    else if (incompletexperiment)
      Consequence.stateInvalid("operation evaluation Experiment correlation and assignment must be complete")
    else if (missingrequiredcorpus || missingrequiredexperiment)
      Consequence.serviceUnavailable("required operation evaluation admission is incomplete")
    else
      Consequence.unit
  }

  private def _operation_evaluation_declaration(
    route: (Component, ServiceDefinition, OperationDefinition)
  ): Option[CmlOperationEvaluationDeclaration] = {
    val (component, _, operation) = route
    component.operationDefinitions
      .find(definition => NamingConventions.equivalentByNormalized(definition.name, operation.name))
      .flatMap(_.evaluation)
      .filterNot(_.isEmpty)
  }

  private def _operation_evaluation_admission_required(
    declaration: CmlOperationEvaluationDeclaration
  ): Boolean =
    declaration.corpus.exists(_.admission == EvaluationAdmissionRequirement.Required) ||
      declaration.experiment.exists(_.admission == EvaluationAdmissionRequirement.Required)

  private def _operation_evaluation_identity(
    route: (Component, ServiceDefinition, OperationDefinition)
  ): OperationEvaluationOperationIdentity = {
    val (component, service, operation) = route
    OperationEvaluationOperationIdentity.fromResolvedRoute(component.componentId.name, service.name, operation.name)
  }

  private def _operation_evaluation_task_decorator(
    route: (Component, ServiceDefinition, OperationDefinition),
    request: Request,
    attemptcapture: OperationEvaluationAttemptCapture,
    executionscope: Option[ScopeContext] = None
  ): org.goldenport.cncf.job.ActionTask => org.goldenport.cncf.job.JobTask =
    task => new OperationEvaluationActionTask(
      task,
      attemptcapture,
      (response, context) => _apply_operation_association_bindings(route, request, response, context),
      executionscope
    )

  private def _operation_evaluation_attempt_capture(
    route: (Component, ServiceDefinition, OperationDefinition)
  ): OperationEvaluationAttemptCapture =
    new OperationEvaluationAttemptCapture(
      _operation_evaluation_identity(route),
      _operation_evaluation_delivery_runtime
    )

  private[cncf] def _prepare_operation_task(
    action: Action,
    task: org.goldenport.cncf.job.ActionTask,
    context: ExecutionContext
  ): Consequence[(org.goldenport.cncf.job.JobTask, ExecutionContext)] =
    _resolve_route(action.request) match {
      case Some(route) =>
        _prepare_operation_task(route, action, task, context)
      case None =>
        Consequence.operationNotFound("operation route")
    }

  private[cncf] def _prepare_component_operation_task(
    action: Action,
    task: org.goldenport.cncf.job.ActionTask,
    context: ExecutionContext
  ): Consequence[(org.goldenport.cncf.job.JobTask, ExecutionContext)] =
    _resolve_route(action.request) match {
      case Some(route) =>
        _prepare_operation_task(route, action, task, context)
      case None =>
        Consequence.success(task -> context)
    }

  private def _prepare_operation_task(
    route: (Component, ServiceDefinition, OperationDefinition),
    action: Action,
    task: org.goldenport.cncf.job.ActionTask,
    context: ExecutionContext
  ): Consequence[(org.goldenport.cncf.job.JobTask, ExecutionContext)] =
    _authorize_operation(route, context).flatMap { _ =>
      val targetscope = route._1.scopeContext.createChildScope(ScopeKind.Action, action.name)
      _restore_presentation_context(route, action.request, context.withScope(targetscope)).flatMap { restoredcontext =>
      val preparedcontext = _prepare_operation_evaluation_context(route, restoredcontext)
      val domainrequest = _domain_request(action.request)
      val attemptcapture = _operation_evaluation_attempt_capture(route)
      val admittedcontext = _resolve_operation_evaluation_admission(route, preparedcontext)
      admittedcontext match {
        case Consequence.Failure(conclusion) =>
          attemptcapture._record_admission_failure(conclusion, preparedcontext)
        case Consequence.Success(_) =>
          ()
      }
      admittedcontext.map { activecontext =>
        _operation_evaluation_task_decorator(
          route,
          domainrequest,
          attemptcapture,
          Some(targetscope)
        )(task) -> activecontext
      }
      }
    }

  private[cncf] def _invoke_spi(
    binding: ResolvedSpiBinding,
    selector: SpiOperationSelector,
    record: Record
  )(using executioncontext: ExecutionContext): Consequence[OperationResponse] =
    if (!binding._target_component.subsystem.contains(this))
      Consequence.serviceUnavailable(
        s"resolved SPI binding belongs to another subsystem: provider=${binding.provider.instanceId.canonicalKey}"
      )
    else
      for {
        route <- _resolve_spi_route(binding, selector)
        request = Request.of(
          component = binding.provider.instanceId.componentId.name,
          service = route._2.name,
          operation = route._3.name,
          properties = record.fields.map(field => Property(field.key, field.value.single, None)).toList
        )
        normalized <- _prepare_filebundle_parameters(route._3, request)
        response <- _execute_resolved_operation(route, normalized, executioncontext)
      } yield response

  private def _resolve_spi_route(
    binding: ResolvedSpiBinding,
    selector: SpiOperationSelector
  ): Consequence[(Component, ServiceDefinition, OperationDefinition)] = {
    val component = binding._target_component
    val services = component.protocol.services.services.toVector
    val exposed = binding.operations.exists { operation =>
      NamingConventions.equivalentByNormalized(operation.operation, selector.operation) &&
        selector.service.forall(requested => operation.service.exists(
          declared => NamingConventions.equivalentByNormalized(declared, requested)
        ))
    }
    val matches = if (!exposed) Vector.empty else selector.service match {
      case Some(servicename) =>
        services
          .filter(service => NamingConventions.equivalentByNormalized(service.name, servicename))
          .flatMap(service => service.operations.operations.toVector
            .filter(operation => NamingConventions.equivalentByNormalized(operation.name, selector.operation))
            .map(operation => (component, service, operation)))
      case None =>
        services.flatMap(service => service.operations.operations.toVector
          .filter(operation => NamingConventions.equivalentByNormalized(operation.name, selector.operation))
          .map(operation => (component, service, operation)))
    }
    matches match {
      case Vector(route) =>
        Consequence.success(route)
      case Vector() =>
        if (!exposed)
          Consequence.operationNotFound(
            s"component API operation is not exposed by contract ${binding.provider.contract}: " +
              s"service=${selector.service.getOrElse("*")}, operation=${selector.operation}"
          )
        else
          Consequence.operationNotFound(
            s"component API operation: component=${binding.provider.component}, " +
              s"instance=${binding.provider.instanceId.instance}, service=${selector.service.getOrElse("*")}, " +
              s"operation=${selector.operation}"
          )
      case xs =>
        Consequence.operationInvalid(
          s"ambiguous component API operation: component=${binding.provider.component}, " +
            s"instance=${binding.provider.instanceId.instance}, operation=${selector.operation}, candidates=${xs.size}"
        )
    }
  }

  private def _execute_query_only_with_metadata(
    request: Request,
    httprequest: Option[HttpRequest]
  )(using executioncontext: ExecutionContext): Consequence[ExecutionResult] = {
    val r: Consequence[ExecutionResult] = for {
      route <- _resolve_route(request) match {
        case Some(r) =>
          Consequence.success(r)
        case None =>
          Consequence.operationNotFound("operation route")
      }
      normalizedrequest <- _prepare_filebundle_parameters(route._3, request)
      response <- {
        val resolvedexecutioncontext =
          _with_http_runtime_parameters(executioncontext, httprequest)
        given ExecutionContext = resolvedexecutioncontext
        if (
          resolvedexecutioncontext.framework.traceJob ||
          _query_only_trace_job_requested(normalizedrequest)
        ) {
          Consequence.operationInvalid("CompositeQuery accepts only direct Query execution; trace-job is not allowed")
        } else
          _execute_resolved_operation(route, normalizedrequest, resolvedexecutioncontext, queryonly = true).map { response =>
            ExecutionResult(response, _execution_metadata(resolvedexecutioncontext))
          }
      }
    } yield response
    _observe_execute_failure(request, r, httprequest, executioncontext = Some(executioncontext))
    r
  }

  private def _query_only_trace_job_requested(
    request: Request
  ): Boolean = {
    val keys = Set(
      RuntimeConfig.debugTraceJobKey,
      RuntimeConfig.runtimeDebugTraceJobKey,
      "cncf.debug.trace-job",
      "cncf.runtime.debug.trace-job",
      "x-textus-debug-trace-job"
    ).map(_.toLowerCase(java.util.Locale.ROOT))
    request.properties.exists { property =>
      keys.contains(property.name.toLowerCase(java.util.Locale.ROOT)) &&
        (property.value.toString.trim.toLowerCase(java.util.Locale.ROOT) match {
          case "true" | "1" | "yes" | "on" => true
          case _ => false
        })
    }
  }

  private def _apply_operation_association_bindings(
    route: (Component, ServiceDefinition, OperationDefinition),
    request: Request,
    response: OperationResponse,
    context: ExecutionContext
  ): Consequence[OperationResponse] = {
    val (component, _, operation) = route
    given ExecutionContext = context
    val childentitybindings =
      _operation_child_entity_bindings(component, operation).filter(_.isAutomaticCreate)
    val associationbindings =
      _operation_association_binding(component, operation).filter(_.isAutomaticCreate).toVector
    val imagebindings =
      _operation_image_binding(component, operation).filter(_.toAssociationBinding.isAutomaticCreate).toVector
    for {
      childsummaries <- childentitybindings.foldLeft(
        Consequence.success(Vector.empty[(CmlOperationChildEntityBinding, ChildEntityBindingSummary)])
      ) { (z, binding) =>
        z.flatMap { xs =>
          _apply_child_entity_binding(component, binding, request, response).map(summary => xs :+ (binding -> summary))
        }
      }
      associationsummaries <- _apply_association_bindings(associationbindings, request, response).recoverWith { conclusion =>
        _compensate_child_entity_bindings(component, childsummaries.reverse)
          .flatMap(_ => Consequence.Failure[Vector[(CmlOperationAssociationBinding, Vector[AssociationBindingAttachResult])]](conclusion))
      }
      _ <- imagebindings.foldLeft(Consequence.unit) { (z, binding) =>
        z.flatMap(_ => _apply_image_binding(component, binding, request, response))
      }.recoverWith { conclusion =>
        _compensate_association_bindings(associationsummaries.reverse)
          .flatMap(_ => _compensate_child_entity_bindings(component, childsummaries.reverse))
          .flatMap(_ => Consequence.Failure[Unit](conclusion))
      }
    } yield response
  }

  private def _operation_business_request(
    route: (Component, ServiceDefinition, OperationDefinition),
    request: Request
  ): Request = {
    val (component, _, operation) = route
    if (_operation_owns_binding_parameters(operation))
      request
    else {
      val declared = _operation_declared_parameter_names(component, operation)
      def _keep_(name: String): Boolean =
        declared.contains(name) || !_is_operation_binding_parameter(component, operation, name)
      request.copy(
        arguments = request.arguments.filter(arg => _keep_(arg.name)),
        properties = request.properties.filter(prop => _keep_(prop.name))
      )
    }
  }

  private def _operation_owns_binding_parameters(
    operation: OperationDefinition
  ): Boolean =
    operation.isInstanceOf[AssociationBindingOperationDefinition] ||
      operation.isInstanceOf[ImageBindingOperationDefinition]

  private def _operation_declared_parameter_names(
    component: Component,
    operation: OperationDefinition
  ): Set[String] = {
    val protocolnames = operation.specification.request.parameters.toVector.flatMap(_.names)
    val cmlnames = component.operationDefinitions
      .find(definition => NamingConventions.equivalentByNormalized(definition.name, operation.name))
      .toVector
      .flatMap(_.parameters.map(_.name))
    (protocolnames ++ cmlnames).toSet
  }

  private def _is_operation_binding_parameter(
    component: Component,
    operation: OperationDefinition,
    name: String
  ): Boolean =
    _operation_image_binding(component, operation).exists(_ => _is_image_binding_parameter(name)) ||
      _operation_association_binding(component, operation).exists(binding => _is_association_binding_parameter(binding, name))

  private def _is_image_binding_parameter(
    name: String
  ): Boolean =
    name.startsWith("imageAttachments.") ||
      name.startsWith("blob.") ||
      name.startsWith("blobId.")

  private def _is_association_binding_parameter(
    binding: CmlOperationAssociationBinding,
    name: String
  ): Boolean =
    (binding.parameters ++
      binding.sourceEntityIdParameters ++
      binding.targetIdParameters ++
      binding.sortOrderParameters).contains(name) ||
      binding.targetIdParameters.exists(p => name == s"${p}.sortOrder")

  private def _apply_association_bindings(
    bindings: Vector[CmlOperationAssociationBinding],
    request: Request,
    response: OperationResponse
  )(using ExecutionContext): Consequence[Vector[(CmlOperationAssociationBinding, Vector[AssociationBindingAttachResult])]] =
    bindings.foldLeft(Consequence.success(Vector.empty[(CmlOperationAssociationBinding, Vector[AssociationBindingAttachResult])])) {
      case (z, binding) =>
        z.flatMap { xs =>
          _apply_association_binding(binding, request, response).map(results => xs :+ (binding -> results))
        }.recoverWith { conclusion =>
          z.flatMap(xs => _compensate_association_bindings(xs.reverse))
            .flatMap(_ => Consequence.Failure[Vector[(CmlOperationAssociationBinding, Vector[AssociationBindingAttachResult])]](conclusion))
        }
    }

  private def _apply_child_entity_binding(
    component: Component,
    binding: CmlOperationChildEntityBinding,
    request: Request,
    response: OperationResponse
  )(using ExecutionContext): Consequence[ChildEntityBindingSummary] =
    ChildEntityBindingWorkflow(component).createChildren(binding, request, response)

  private def _compensate_child_entity_bindings(
    component: Component,
    summaries: Vector[(CmlOperationChildEntityBinding, ChildEntityBindingSummary)]
  )(using ExecutionContext): Consequence[Unit] = {
    val workflow = ChildEntityBindingWorkflow(component)
    summaries.foldLeft(Consequence.unit) {
      case (z, (binding, summary)) =>
        z.flatMap(_ => workflow.compensate(binding, summary))
    }
  }

  private def _compensate_association_bindings(
    summaries: Vector[(CmlOperationAssociationBinding, Vector[AssociationBindingAttachResult])]
  )(using ExecutionContext): Consequence[Unit] =
    summaries.foldLeft(Consequence.unit) {
      case (z, (binding, results)) =>
        z.flatMap { _ =>
          val storagepolicy = _association_storage_policy(binding.domain)
          AssociationBindingWorkflow(
            AssociationRepository.entityStore(storagepolicy),
            storagepolicy
          ).compensate(results)
        }
    }

  private def _apply_association_binding(
    binding: CmlOperationAssociationBinding,
    request: Request,
    response: OperationResponse
  )(using ExecutionContext): Consequence[Vector[AssociationBindingAttachResult]] = {
    val storagepolicy = _association_storage_policy(binding.domain)
    val workflow = AssociationBindingWorkflow(
      AssociationRepository.entityStore(storagepolicy),
      storagepolicy
    )
    AssociationBindingWorkflow.extract(binding, request).flatMap {
      case Vector() =>
        Consequence.success(Vector.empty)
      case _ =>
        for {
          sourceid <- AssociationBindingWorkflow.resolveSourceEntityId(binding, request, response)
          results <- workflow.attachExistingTargetResults(sourceid, binding, request)
        } yield results
    }
  }

  private def _apply_image_binding(
    component: Component,
    binding: CmlOperationImageBinding,
    request: Request,
    response: OperationResponse
  )(using ExecutionContext): Consequence[Unit] =
    BlobAttachmentWorkflow.extract(
      request,
      acceptsUpload = binding.acceptsUpload,
      acceptsExistingBlobId = binding.acceptsExistingBlobId
    ).flatMap {
      case attachment if attachment.isEmpty =>
        Consequence.unit
      case attachment =>
        for {
          sourceid <- AssociationBindingWorkflow.resolveSourceEntityId(binding.toAssociationBinding, request, response)
          service <- BlobPayloadSupport.service(component)
          workflow = BlobAttachmentWorkflow(
            service.blobStore,
            BlobRepository.entityStore(),
            AssociationRepository.entityStore(AssociationStoragePolicy.blobAttachmentDefault)
          )
          _ <- workflow.attachToEntity(sourceid, attachment)
        } yield ()
    }

  private def _operation_child_entity_bindings(
    component: Component,
    operation: OperationDefinition
  ): Vector[CmlOperationChildEntityBinding] =
    operation match {
      case x: ChildEntityBindingOperationDefinition =>
        x.childEntityBindings
      case _ =>
        component.operationDefinitions
          .find(x => NamingConventions.equivalentByNormalized(x.name, operation.name))
          .map(_.childEntityBindings)
          .getOrElse(Vector.empty)
    }

  private def _operation_association_binding(
    component: Component,
    operation: OperationDefinition
  ): Option[CmlOperationAssociationBinding] =
    operation match {
      case x: AssociationBindingOperationDefinition =>
        Some(x.associationBinding)
      case _ =>
        component.operationDefinitions
          .find(x => NamingConventions.equivalentByNormalized(x.name, operation.name))
          .flatMap(_.associationBinding)
    }

  private def _operation_image_binding(
    component: Component,
    operation: OperationDefinition
  ): Option[CmlOperationImageBinding] =
    operation match {
      case x: ImageBindingOperationDefinition =>
        Some(x.imageBinding)
      case _ =>
        component.operationDefinitions
          .find(x => NamingConventions.equivalentByNormalized(x.name, operation.name))
          .flatMap(_.imageBinding)
    }

  private def _association_storage_policy(domain: String): AssociationStoragePolicy =
    if (domain == AssociationDomain.BlobAttachment.value)
      AssociationStoragePolicy.blobAttachmentDefault
    else if (domain == AssociationDomain.MediaAttachment.value)
      AssociationStoragePolicy.mediaAttachmentDefault
    else if (domain == AssociationDomain.TagAttachment.value)
      AssociationStoragePolicy.tagAttachmentDefault
    else
      AssociationStoragePolicy.shared

  private def _observe_execute_failure[A](
    request: Request,
    r: Consequence[A],
    httprequest: Option[HttpRequest] = None,
    route: Option[(Component, ServiceDefinition, OperationDefinition)] = None,
    executioncontext: Option[ExecutionContext] = None
  ): Unit =
    r match {
      case Consequence.Failure(c) =>
        try {
          val selected = route.orElse(_resolve_route(request))
          val confidentiality = selected.map { case (component, _, operation) =>
            OperationConfidentiality.combined(component, operation.name, Some(operation))
          }.getOrElse(Map.empty)
          val credentials = ConclusionDisclosure.credentials(httprequest, Some(request), confidentiality)
          val conclusion = ConclusionDisclosure.log(c, confidentiality, credentials)
          val attributes = Record.data("status" -> c.status.webCode.code, "conclusion" -> conclusion) ++
            Record.dataOption(
              "component" -> selected.map(value => ConclusionDisclosure.sanitizeText(value._1.componentId.name, credentials)),
              "service" -> selected.map(value => ConclusionDisclosure.sanitizeText(value._2.name, credentials)),
              "operation" -> selected.map(value => ConclusionDisclosure.sanitizeText(value._3.name, credentials)),
              "traceId" -> executioncontext.map(value => ConclusionDisclosure.sanitizeText(value.observability.traceId.print, credentials)),
              "correlationId" -> executioncontext.flatMap(_.observability.correlationId.map(value =>
                ConclusionDisclosure.sanitizeText(value.print, credentials))))
          val _ = _subsystem_scope_context.observe_error(
            "execute_failed conclusion=" + RecordEncoder.json(conclusion), attributes = attributes)
        } catch {
          // Observation cannot change the operation result or authorize a retry.
          case scala.util.control.NonFatal(_) => ()
        }
      case _ =>
        ()
    }

  private def _observe_operation_request_validation_failure[A](
    route: (Component, ServiceDefinition, OperationDefinition),
    request: Request,
    result: Consequence[A],
    context: ExecutionContext
  ): Unit =
    {
      val (component, service, operation) = route
      OperationRequestValidationObserver.observeFailure(
        componentName = component.componentId.name,
        serviceName = service.name,
        operationName = operation.name,
        operation = Some(operation),
        request = request,
        result = result,
        context = context
      )
    }

  def executeWired(
    binding: GenericSubsystemResolvedWiringBinding,
    request: Request
  ): Consequence[Subsystem.WiredExecutionResult] =
    executeWired(Some(binding), request)

  def executeWired(
    binding: Option[GenericSubsystemResolvedWiringBinding],
    request: Request
  ): Consequence[Subsystem.WiredExecutionResult] =
    for {
      mediatedrequest <- _apply_request_glue(binding, request)
      response <- execute(mediatedrequest)
      mediatedresponse <- _apply_response_glue(binding, mediatedrequest, response)
    } yield mediatedresponse

  def executeAction(action: Action): Consequence[OperationResponse] =
    _with_managed_datastore_lease_c { _ => _resolve_route(action.request) match {
      case Some((component, _, operation)) =>
        executionProfileC.flatMap { profile =>
          IngressSecurityResolver.resolve(
            profile,
            component.logic.executionContext(),
            _request_security_attributes(action.request, operation)
          ).flatMap { security =>
            _execute_action_c(action, security.executionContext)
          }
        }
      case None =>
        Consequence.operationNotFound("operation route")
    }}

  private[cncf] def _execute_action_c(
    action: Action,
    context: ExecutionContext
  ): Consequence[OperationResponse] =
    _with_managed_datastore_lease_c { _ => _resolve_route(action.request) match {
      case Some(route) =>
        _execute_action_c(route, action, context)
      case None =>
        Consequence.operationNotFound("operation route")
    }}

  private[cncf] def _execute_component_action_c(
    component: Component,
    action: Action,
    context: ExecutionContext
  ): Consequence[OperationResponse] =
    _with_managed_datastore_lease_c { _ => _resolve_route(action.request) match {
      case Some(route) =>
        _execute_action_c(route, action, context)
      case None =>
        component.logic._execute_action(action, context, identity)
    }}

  private def _execute_action_c(
    route: (Component, ServiceDefinition, OperationDefinition),
    action: Action,
    context: ExecutionContext
  ): Consequence[OperationResponse] =
    _with_managed_datastore_lease_c { _ => _authorize_operation(route, context).flatMap { _ =>
      _restore_presentation_context(route, action.request, context).flatMap { restoredcontext =>
      if (context.operationEvaluation.invocation.isEmpty) {
        context.runtime.clearExecutionMetadata()
        if (context.scope.kind != ScopeKind.Action)
          ExecutionContext.clearExecutionResponse(context)
      }
      val domainrequest = _domain_request(action.request)
      val preparedcontext = _prepare_operation_evaluation_context(route, restoredcontext)
      val attemptcapture = _operation_evaluation_attempt_capture(route)
      val result = _resolve_operation_evaluation_admission(route, preparedcontext).flatMap { activecontext =>
        route._1.logic._execute_action(
          action,
          activecontext,
          _operation_evaluation_task_decorator(route, domainrequest, attemptcapture)
        )
      }
      result match {
        case Consequence.Failure(conclusion) =>
          attemptcapture._record_admission_failure(conclusion, preparedcontext)
        case Consequence.Success(_) =>
          ()
      }
      result
      }
    }}

  private def _authorize_operation(
    route: (Component, ServiceDefinition, OperationDefinition),
    ctx: ExecutionContext
  ): Consequence[Unit] = {
    runtimeOperationSecurityPolicyC.flatMap { policy =>
      val (component, service, operation) = route
      val selector = s"${component.componentId.name}.${service.name}.${operation.name}"
      val displayselector = s"${component.displayName}.${service.name}.${operation.name}"
      val rule = if (component.componentId == BuiltinComponentIdentity.ADMIN)
        Some(AdminAuthorizationPolicy.operationRule(displayselector, policy))
      else operation match {
        case provider: OperationAuthorizationProvider =>
          Some(provider.operationAuthorization(policy))
        case _ =>
          _cml_operation_authorization_rule(component, operation.name)
            .orElse(descriptor.flatMap(_.operationAuthorizationRule(selector)))
            .orElse(descriptor.flatMap(_.operationAuthorizationRule(displayselector)))
      }
      rule match {
        case Some(r) =>
          given ExecutionContext = _operation_authorization_context(ctx, policy)
          OperationAuthorization.authorize(selector, r)
        case _ =>
          Consequence.unit
      }
    }
  }

  private def _cml_operation_authorization_rule(
    component: Component,
    operationname: String
  ): Option[org.goldenport.cncf.security.OperationAuthorizationRule] =
    component.operationDefinitions
      .find(x => _normalize_operation_name(x.name) == _normalize_operation_name(operationname))
      .flatMap(_.operationAuthorization)

  private def _normalize_operation_name(name: String): String =
    Option(name).getOrElse("").replace("-", "").replace("_", "").toLowerCase(java.util.Locale.ROOT)

  private def _is_explicit_anonymous_capable_access_policy(policy: Option[String]): Boolean =
    policy.map(_.trim.toLowerCase(java.util.Locale.ROOT)).exists {
      case "public" | "anonymous_only" | "anonymous-only" => true
      case _ => false
    }

  private def _operation_authorization_context(
    ctx: ExecutionContext,
    policy: RuntimeOperationSecurityPolicy
  ): ExecutionContext = {
    val runtime = new RuntimeContext(
      core = ctx.runtime.core,
      unitofworksupplier = () => ctx.unitOfWork,
      unitofworkinterpreterfn = ctx.runtime.unitOfWorkInterpreter,
      commitaction = _ => (),
      abortaction = _ => (),
      disposeaction = _ => (),
      token = "operation-authorization",
      context = ctx.runtime.context,
      operationMode = policy.operationMode,
      transitionValidationHook = ctx.runtime.transitionValidationHook,
      entityCreateDefaultsPolicy = ctx.runtime.entityCreateDefaultsPolicy
    )
    ExecutionContext.withRuntimeContext(ctx, runtime)
  }

  private def _to_response(
    request: Request,
    response: OperationResponse
  ): Response =
    OperationResponseFormatter.toResponse(request, response, _http_run_mode)

  private def _to_response(
    request: Request,
    response: OperationResponse,
    metadata: RuntimeContext.ExecutionMetadata
  ): Response =
    OperationResponseFormatter.toResponse(request, response, _http_run_mode, metadata)

  private def _to_response(
    request: Request,
    response: OperationResponse,
    metadata: RuntimeContext.ExecutionMetadata,
    executionresponse: Option[RuntimeContext.ExecutionResponseMetadata]
  ): Response =
    OperationResponseFormatter.toResponse(
      request,
      response,
      _http_run_mode,
      metadata,
      executionresponse
    )

  private def _execution_metadata(
    ctx: ExecutionContext
  ): RuntimeContext.ExecutionMetadata = {
    val response = ExecutionContext.currentExecutionResponseState(ctx)
    val diagnostics = ctx.runtime.executionMetadata
    diagnostics.copy(
      responseJobId = response.responseJobId.orElse(diagnostics.responseJobId),
      debugJobId = response.debugJobId.orElse(diagnostics.debugJobId)
    )
  }

  private def _apply_request_glue(
    binding: Option[GenericSubsystemResolvedWiringBinding],
    request: Request
  ): Consequence[Request] =
    _glue_mode(binding, "request/mode") match {
      case "passthrough" =>
        Consequence.success(request)
      case other =>
        Consequence.operationInvalid(s"unsupported request glue mode: ${other}")
    }

  private def _apply_response_glue(
    binding: Option[GenericSubsystemResolvedWiringBinding],
    request: Request,
    response: Response
  ): Consequence[Subsystem.WiredExecutionResult] = {
    val requestmode = _glue_mode(binding, "request/mode")
    val responsemode = _glue_mode(binding, "response/mode")
    responsemode match {
      case "passthrough" =>
        Consequence.success(
          Subsystem.WiredExecutionResult(
            request = request,
            response = response,
            glueApplied = Record.data(
              "request_mode" -> requestmode,
              "response_mode" -> responsemode
            )
          )
        )
      case other =>
        Consequence.operationInvalid(s"unsupported response glue mode: ${other}")
    }
  }

  private def _glue_mode(
    binding: Option[GenericSubsystemResolvedWiringBinding],
    key: String
  ): String =
    binding
      .map(_.glue)
      .flatMap(_.asMap.get(key))
      .map(_.toString)
      .filter(_.nonEmpty)
      .getOrElse("passthrough")

  private def _domain_request(
    request: Request,
    origin: Origin = Origin.Canonical
  ): Request = {
    val httpderived = origin match {
      case Origin.HttpIngress(_) => true
      case Origin.Canonical => request.source.exists {
        case Request.Source.Http(_) => true
        case _ => false
      }
    }
    def _is_context_key_(name: String): Boolean =
      httpderived && PresentationContextIngress._is_context_query_key(name)
    request.copy(
      properties = request.properties.filterNot(p => _is_framework_or_query_property(p.name) || _is_context_key_(p.name)),
      arguments = request.arguments.filterNot(p => _is_framework_or_security_argument(p.name) || _is_context_key_(p.name)),
      switches = request.switches.filterNot(p => _is_context_key_(p.name))
    )
  }

  private def _with_http_runtime_parameters(
    ctx: ExecutionContext,
    req: Option[HttpRequest]
  ): ExecutionContext =
    _http_site_base_url_property(ctx, req) match {
      case Some(prop) =>
        val parent = Some(ctx.runtime.resolvedParameters)
        ctx.runtime.setResolvedParameters(
          ResolvedParameters.fromFrameworkProperties(
            properties = List(prop),
            kind = "http",
            parent = parent
          )
        )
        ctx
      case None => ctx
    }

  private def _http_site_base_url_property(
    ctx: ExecutionContext,
    req: Option[HttpRequest]
  ): Option[Property] =
    if (_has_resolved_site_base_url(ctx))
      None
    else
      for {
        request <- req
        scheme <- request.context.scheme.map(_.trim).filter(_.nonEmpty)
        authority <- request.context.authority.map(_.trim).filter(_.nonEmpty)
      } yield Property(RuntimeConfig.siteBaseUrlKey, s"$scheme://$authority", None)

  private def _has_resolved_site_base_url(
    ctx: ExecutionContext
  ): Boolean =
    _site_base_url_keys.exists { key =>
      ctx.runtime.resolvedParameters.get(key)
        .map(param => ResolvedParameter.format_value(param.value).trim)
        .exists(_.nonEmpty)
    }

  private def _is_framework_or_query_property(
    name: String
  ): Boolean =
    if (name == null)
      false
    else if (ConclusionDisclosure.isCookieMetadata(name))
      true
    else if (_is_job_input_property(name))
      false
    else if (_is_operation_origin_slot_property(name))
      false
    else if (
      name.equalsIgnoreCase(
        EntityMutationAdapterDefaults.profilePropertyName
      )
    )
      false
    else if (
      name.equalsIgnoreCase(
        EntityRevisionTransport.observedRevisionPropertyName
      )
    )
      false
    else {
      val lower = name.toLowerCase(java.util.Locale.ROOT)
      name.startsWith("textus.") ||
        name.startsWith("cncf.") ||
        lower == "x-textus-session" ||
        lower.startsWith("x-textus-debug-")
    }

  private def _is_operation_origin_slot_property(
    name: String
  ): Boolean = {
    val lower = Option(name).getOrElse("").toLowerCase(java.util.Locale.ROOT)
      _http_name_matches(lower, "x-textus-debug-request-kind") ||
      _http_name_matches(lower, "x-textus-operation-origin-slot") ||
      _http_name_matches(lower, "textus.operation.origin.slot")
  }

  private def _is_job_input_property(
    name: String
  ): Boolean =
    name == "cncf.job.input" || name.startsWith("cncf.job.input.")

  private def _is_framework_or_security_argument(
    name: String
  ): Boolean =
    if (name == null)
      false
    else {
      val lower = name.toLowerCase(java.util.Locale.ROOT)
      ConclusionDisclosure.isCookieMetadata(name) ||
        name.startsWith("textus.") ||
        name.startsWith("cncf.") ||
        lower == "x-textus-session" ||
        lower.startsWith("x-textus-debug-") ||
        name.startsWith("security.") ||
        name.startsWith("crud.") ||
        name == "principalId" ||
        name == "principal_id" ||
        name == "subjectId" ||
        name == "subject_id" ||
        name == "privilege" ||
        name == "capability" ||
        name == "capabilities"
    }

  private[cncf] def _http_operation(request: HttpRequest): Option[OperationDefinition] =
    _resolve_route(request).map(_._3)

  private def _resolve_route(
    req: HttpRequest
  ): Option[(Component, ServiceDefinition, OperationDefinition)] = {
    val segments = req.pathParts
    val spec = if (_is_spec_route(segments)) _resolve_spec_route(segments) else None
    spec.orElse {
      val normalizedsegments =
        PathPreNormalizer.rewriteSegments(segments, _http_run_mode, _alias_resolver)
      normalizedsegments match {
        case Vector(componentname, servicename, operationname) =>
          _resolve_route_via_resolver(componentname, servicename, operationname)
        case _ =>
          None
      }
    }
  }

  private def _resolve_route_via_resolver(
    componentname: String,
    servicename: String,
    operationname: String
  ): Option[(Component, ServiceDefinition, OperationDefinition)] = {
    val selector = s"$componentname.$servicename.$operationname"
    val resolved = _resolver.resolveWithNotices(selector)
    globalRuntimeContextOption.foreach(
      context => ComponentIdentityCompatibilityObserver.observe(context.assemblyReport, resolved.notices)
    )
    resolved.result match {
      case ResolutionResult.Resolved(_, component, service, operation) =>
        for {
          component <- findComponent(ComponentId(component))
          service <- component.protocol.services.services.find(_.name == service)
          operation <- _find_operation(service, operation)
        } yield (component, service, operation)
      case _ =>
        None
    }
  }

  private def _find_operation(
    service: ServiceDefinition,
    name: String
  ): Option[OperationDefinition] =
    service.operations.operations.find(_.name == name)

  private def _resolve_route(
    request: Request
  ): Option[(Component, ServiceDefinition, OperationDefinition)] = {
    (request.component, request.service) match {
      case (Some(componentname), Some(servicename)) =>
        _resolve_route_via_resolver(componentname, servicename, request.operation)
      case (None, Some(serviceid)) =>
        _resolve_route(serviceid, request.operation)
      case _ =>
        None
    }
  }

  private def _resolve_route(
    serviceid: String,
    operationname: String
  ): Option[(Component, ServiceDefinition, OperationDefinition)] = {
    serviceid.split("\\.", -1).toVector match {
      case parts if parts.size >= 2 && parts.forall(_.nonEmpty) =>
        val componentname = parts.dropRight(1).mkString(".")
        val servicename = parts.last
        _resolve_route_via_resolver(componentname, servicename, operationname)
      case _ =>
        None
    }
  }

  private def _resolve_spec_route(
    segments: Vector[String]
  ): Option[(Component, ServiceDefinition, OperationDefinition)] = {
    val specsegments = segments match {
      case Vector("spec-old", rest @ _*) =>
        rest.toVector
      case _ =>
        segments
    }
    val opsegment = specsegments match {
      case Vector("spec", "export", op) =>
        Some(op)
      case Vector("spec", "current", op) =>
        Some(op)
      case Vector("export", op) =>
        Some(op)
      case Vector("current", op) =>
        Some(op)
      case Vector("spec", op) =>
        Some(op)
      case Vector("openapi") =>
        Some("openapi")
      case Vector("openapi.json") =>
        Some("openapi.json")
      case Vector("openapi.html") =>
        Some("openapi.html")
      case _ =>
        None
    }
    opsegment.flatMap { op =>
      val operationname = op match {
        case "openapi" | "openapi.json" => "openapi"
        case other => other
      }
      val locator = ComponentIdLocator(BuiltinComponentIdentity.SPECIFICATION)
      for {
        component <- _component_space.find(locator)
        service <- component.protocol.services.services.find(_.name == "export")
        operation <- service.operations.operations.find(_.name == operationname)
      } yield (component, service, operation)
    }
  }

  private def _is_spec_route(
    segments: Vector[String]
  ): Boolean =
    segments match {
      case Vector("spec-old", _*) => true
      case Vector("spec", _*) => true
      case Vector("export", _*) => true
      case Vector("current", _*) => true
      case Vector("openapi") => true
      case Vector("openapi.json") => true
      case Vector("openapi.html") => true
      case _ => false
    }

  private def _execute_http_with_execution_response(
    component: Component,
    service: ServiceDefinition,
    operation: OperationDefinition,
    req: HttpRequest
  ): HttpExecutionEnvelope = {
//    _ensure_system_context(component)
    val _ = service
    val route = Some((component, service, operation))
    val r: Consequence[HttpExecutionEnvelope] = for {
      ingress <- Consequence.fromOption(
        component.protocol.handler.ingresses
          .findByInput(classOf[HttpRequest]),
        "HTTP ingress not configured"
      )
      request0 <- operation match {
        case selected: org.goldenport.cncf.display.DisplayHttpOperation => selected._encode_http_request_c(req)
        case _ => ingress.encode(operation, req)
      }
      request1 = _with_framework_properties(request0, req)
      request = request1.component match {
        case Some(_) => request1
        case None =>
          Request.ofHttpRequest(
            req,
            component = component.componentId.name,
            service = service.name,
            operation = operation.name,
            arguments = request1.arguments,
            switches = request1.switches,
            properties = request1.properties
          )
      }
      // enrichedRequest = if (component.name == DebugComponent.name) {
      //   val metadata = List(
      //     Property("http.method", req.method.name, None),
      //     Property("http.path", req.path.asString, None)
      //   )
      //   request.copy(properties = request.properties ++ metadata)
      // } else {
      //   request
      // }
      normalized <- _prepare_filebundle_parameters(operation, request)
      // Route HTTP ingress through the standard request execution path so
      // request-derived execution mode, security, and other ingress context
      // are applied consistently with command/client execution.
      result = _execute_standard(normalized, Some(req), Origin.HttpIngress(req))
      response = result.result match {
        case Consequence.Success(OperationResponse.Http(http)) => http
        case Consequence.Success(other) => _egress(component).encode(operation,
          _to_response(normalized, other, result.metadata, result.executionresponse))
        case Consequence.Failure(conclusion) => _failure_response(conclusion, Some(req), route, Some(normalized))
      }
    } yield HttpExecutionEnvelope(response, result.metadata, result.executionresponse)
    r match {
      case Consequence.Success(result) => result
      case Consequence.Failure(c) =>
        val request = Request.ofHttpRequest(req, component.componentId.name, service.name, operation.name)
        _observe_execute_failure(request, r, Some(req), route)
        HttpExecutionEnvelope(_failure_response(c, Some(req), route, Some(request)), RuntimeContext.ExecutionMetadata.empty, None)
    }
  }

  private def _egress(
    component: Component
  ): Egress[HttpResponse] =
    component.protocol.handler.egresses
      .findByOutput(classOf[HttpResponse])
      .getOrElse {
        throw new IllegalStateException("HTTP egress not configured")
      }

  private def _prepare_filebundle_parameters(
    operation: OperationDefinition,
    req: Request
  ): Consequence[Request] = {
    val names = operation.specification.request.parameters
      .filter(_is_filebundle_parameter)
      .flatMap(_.names)
      .toSet
    if (names.isEmpty) {
      Consequence.success(req)
    } else {
      for {
        arguments <- Consequence.zipN(req.arguments.map { argument =>
          if (names.contains(argument.name))
            FileBundle.create(argument.name, argument.value).map(v => argument.copy(value = v))
          else
            Consequence.success(argument)
        })
        properties <- Consequence.zipN(req.properties.map { property =>
          if (names.contains(property.name))
            FileBundle.create(property.name, property.value).map(v => property.copy(value = v))
          else
            Consequence.success(property)
        })
      } yield req.copy(arguments = arguments.toList, properties = properties.toList)
    }
  }

  private def _is_filebundle_parameter(
    parameter: ParameterDefinition
  ): Boolean =
    parameter.datatype == XFileBundle ||
      Option(parameter.datatype).map(_.name).exists { name =>
        _normalize_datatype_name(name) == "filebundle"
      }

  private def _normalize_datatype_name(
    name: String
  ): String =
    name.toLowerCase(java.util.Locale.ROOT).filter(_.isLetterOrDigit)

  private def _framework_properties_from_http(
    req: HttpRequest
  ): List[Property] = {
    val query = _http_query_record(req).asMap.toVector.collect {
      case (name, value) if name != "cncf.presentationContext" && _is_http_framework_key(name) =>
        Property(name, value.toString, None)
    }
    val form = _http_form_framework_passthrough_keys.flatMap { name =>
      req.form.getString(name).filter(_.nonEmpty).map(value => Property(name, value, None))
    }
    val header = req.header.asMap.toVector.collect {
      case (name, value) if _http_name_matches(name, "authorization") =>
        Property("authorization", value.toString, None)
      case (name, value) if _http_name_matches(name, "cookie") =>
        Property("cookie", value.toString, None)
      case (name, value) if _http_name_matches(name, "x-textus-debug-calltree") =>
        Property("x-textus-debug-calltree", value.toString, None)
      case (name, value) if _http_name_matches(name, "x-textus-debug-trace-job") =>
        Property("x-textus-debug-trace-job", value.toString, None)
      case (name, value) if _http_name_matches(name, "x-textus-debug-save-calltree") =>
        Property("x-textus-debug-save-calltree", value.toString, None)
      case (name, value) if _http_name_matches(name, "x-textus-debug-calltree-sql") =>
        Property("x-textus-debug-calltree-sql", value.toString, None)
      case (name, value) if _http_name_matches(name, "x-textus-debug-request-kind") =>
        Property("x-textus-debug-request-kind", value.toString, None)
      case (name, value) if _http_name_matches(name, "x-textus-operation-origin-slot") =>
        Property("x-textus-operation-origin-slot", value.toString, None)
      case (name, value) if _http_name_matches(name, "x-textus-session") =>
        Property("x-textus-session", value.toString, None)
      case (name, value) if _http_name_matches(name, "x-cncf-session") =>
        Property("x-cncf-session", value.toString, None)
      case (name, value)
          if _http_name_matches(
            name,
            EntityMutationAdapterDefaults.profilePropertyName
          ) =>
        Property(
          EntityMutationAdapterDefaults.profilePropertyName,
          value.toString,
          None
        )
      case (name, value)
          if _http_name_matches(
            name,
            EntityRevisionTransport.observedRevisionPropertyName
          ) =>
        Property(
          EntityRevisionTransport.observedRevisionPropertyName,
          value.toString,
          None
        )
    }
    (query ++ form ++ header).toList
  }

  private def _with_framework_properties(
    request: Request,
    httprequest: HttpRequest
  ): Request = {
    val additions = _framework_properties_from_http(httprequest)
    val additionnames = additions.iterator.map(_.name.toLowerCase(java.util.Locale.ROOT)).toSet
    val retained = request.properties.filterNot { property =>
      additionnames.contains(property.name.toLowerCase(java.util.Locale.ROOT))
    }
    request.copy(properties = retained ++ additions)
  }

  private def _http_query_record(
    req: HttpRequest
  ): Record = {
    val fallback = _http_query_record_from_uri(req)
    if (req.query.isEmpty)
      fallback.getOrElse(Record.empty)
    else
      fallback match {
        case Some(record) if !record.isEmpty =>
          Record.create(record.asMap.toVector ++ req.query.asMap.toVector)
        case _ =>
          req.query
      }
  }

  private def _http_query_record_from_uri(
    req: HttpRequest
  ): Option[Record] =
    _http_query_record_from_string(req.context.originalUri)

  private def _http_query_record_from_string(
    value: Option[String]
  ): Option[Record] =
    value.flatMap { text =>
      val i = text.indexOf('?')
      if (i < 0)
        None
      else {
        val raw = text.substring(i + 1)
        val j = raw.indexOf('#')
        val query = if (j < 0) raw else raw.substring(0, j)
        val genericquery = PresentationContextIngress._without_context_query(query)
        if (genericquery.isEmpty) None else Some(HttpRequest.parseQuery(genericquery))
      }
    }

  private def _is_http_framework_key(
    name: String
  ): Boolean =
    name.startsWith("textus.") ||
      name.startsWith("cncf.") ||
      name.startsWith("query.")

  private def _http_name_matches(
    name: String,
    canonical: String
  ): Boolean =
    _http_name_key(name) == _http_name_key(canonical)

  private def _http_name_key(name: String): String =
    Option(name)
      .getOrElse("")
      .toLowerCase(java.util.Locale.ROOT)
      .filter(_.isLetterOrDigit)

  private def _http_form_framework_passthrough_keys: Vector[String] =
    Vector(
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

  private def _not_found(): HttpResponse =
    HttpResponse.notFound()

  private def _controlled_test_execution_profile_c: Consequence[SubsystemExecutionProfile] =
    if (
      _controlled_test_execution &&
      _resolved_security_wiring.authentication.enabledProviders.isEmpty &&
      _resolved_security_wiring.authentication.localSubject.isEmpty
    )
      Consequence.success(SubsystemExecutionProfile.ControlledTest)
    else if (
      _descriptor.isEmpty &&
      _is_test_runtime &&
      _allows_controlled_test_execution
    )
      Consequence.success(SubsystemExecutionProfile.ControlledTest)
    else
      RuntimeTestDescriptor.load(configuration).flatMap {
        case Some(_) => Consequence.success(SubsystemExecutionProfile.ControlledTest)
        case None => Consequence.securityPermissionDenied(
          "Subsystem execution requires fixed-user or authenticated-user wiring; controlled test execution requires an explicit runtime test descriptor."
        )
      }

  private def _is_test_runtime: Boolean =
    sys.props.get("textus.test").exists { value =>
      val normalized = value.trim.toLowerCase(java.util.Locale.ROOT)
      normalized == "true" || normalized == "1" || normalized == "yes" || normalized == "on"
    }

  private def _allows_controlled_test_execution: Boolean = true

  private def _request_security_attributes(
    request: Request,
    operation: OperationDefinition
  ): Map[String, String] = {
    val declarednames = operation.specification.request.parameters
      .flatMap(_.names).map(AuthenticationRequest.normalizeToken).toSet
    val businesssession = declarednames.contains(AuthenticationRequest.normalizeToken("sessionId"))
    def _is_business_session_(name: String): Boolean =
      businesssession && AuthenticationRequest.normalizeToken(name) == AuthenticationRequest.normalizeToken("sessionId")
    val properties = request.properties.filterNot(property => ConclusionDisclosure.isCookieMetadata(property.name))
      .foldLeft(Map.empty[String, String]) { (z, property) =>
      val value = Option(property.value).map(_.toString).getOrElse("")
      if (property.name.nonEmpty && value.nonEmpty && !_is_business_session_(property.name))
        z.updated(property.name, value)
      else z
    }
    request.arguments.filterNot(argument => ConclusionDisclosure.isCookieMetadata(argument.name))
      .foldLeft(properties) { (z, argument) =>
      val value = Option(argument.value).map(_.toString).getOrElse("")
      if (argument.name.nonEmpty && value.nonEmpty && !_is_business_session_(argument.name))
        z.updated(argument.name, value)
      else z
    }
  }

  private def _internal_error(): HttpResponse =
    HttpResponse.internalServerError()

  private def _failure_response(
    c: org.goldenport.Conclusion,
    httprequest: Option[HttpRequest] = None,
    route: Option[(Component, ServiceDefinition, OperationDefinition)] = None,
    request: Option[Request] = None
  ): HttpResponse = {
    val confidentiality = route.map { case (component, _, operation) =>
      OperationConfidentiality.combined(component, operation.name, Some(operation))
    }.getOrElse(Map.empty)
    val credentials = ConclusionDisclosure.credentials(httprequest, request, confidentiality)
    val accept = httprequest.toVector.flatMap(_.header.fields).collect {
      case field if field.key.equalsIgnoreCase("Accept") => field.value.single
    }.collect { case value: String => value.toLowerCase(java.util.Locale.ROOT) }.mkString(",")
    val yaml = accept.contains("application/yaml") || accept.contains("text/yaml") || accept.contains("application/x-yaml")
    val plain = accept.contains("text/plain") && !accept.contains("application/json") && !yaml
    if (plain) HttpFailureTransportMetadata.attach(
      HttpResponse.text(_http_status(c), ConclusionDisclosure.message(c, credentials, confidentiality)), c)
    else {
      val mode = runtimeOperationSecurityPolicyC.toOption.map(_.operationMode)
        .getOrElse(org.goldenport.cncf.config.OperationMode.Production)
      val error = StructuredHttpError.fromConclusion(c, httprequest.map(_.path.asString).getOrElse(""),
        httprequest.map(_.method.name).getOrElse(""), mode,
        component = route.map(_._1.componentId.name), service = route.map(_._2.name), operation = route.map(_._3.name))
      val record = error._envelope_record(httprequest.map(ConclusionDisclosure.detail).getOrElse(ConclusionDisclosure.Detail.Standard),
        confidentiality, credentials)
      val body = if (yaml) RecordEncoder.yaml(record) else RecordEncoder.json(record)
      HttpFailureTransportMetadata.markStructured(HttpResponse.Text(_http_status(c),
        ContentType(MimeType(if (yaml) "application/yaml" else "application/json"), Some(java.nio.charset.StandardCharsets.UTF_8)),
        Bag.text(body)))
    }
  }

  private def _http_status(c: org.goldenport.Conclusion): HttpStatus =
    HttpFailureTransportMetadata.httpStatus(c)

  private val _alias_resolver: AliasResolver = aliasResolver
  private val _http_run_mode: RunMode = runMode

  // private def _ensure_system_context(
  //   component: Component
  // ): Unit = {
  //   val system = component.systemContext
  //   val snapshot = system.configSnapshot
  //   val mode = snapshot.get("cncf.mode")
  //   if (!mode.contains("server")) {
  //     val runtimeVersion = CncfVersion.current
  //     val subsystemVersion = version.getOrElse(runtimeVersion)
  //     val updated = snapshot ++ Map(
  //       "cncf.mode" -> "server",
  //       "cncf.subsystem" -> name,
  //       "cncf.runtime.version" -> runtimeVersion,
  //       "cncf.subsystem.version" -> subsystemVersion
  //     )
  //     component.withSystemContext(system.copy(configSnapshot = updated))
  //   }
  // }

  private def _component_id(name: String): ComponentId =
    ComponentId(name)

  private def _component_instance_id(
    id: ComponentId
  ): ComponentInstanceId =
    ComponentInstanceId.default(id)

  private def _header_value(
    header: Record,
    key: String
  ): Option[String] =
    header.asMap.collectFirst {
      case (name, value) if name.equalsIgnoreCase(key) => value.toString
    }
}

object Subsystem {
  private[cncf] final class ComponentCollectionSnapshotAdmission private[Subsystem] (
    private val provider: SqlDataStore,
    private val domain: ComponentEventDomain,
    private val root: DataStore.CollectionId
  ) {
    private val issuingThread = Thread.currentThread()
    @volatile private var active = true

    private[Subsystem] def close(): Unit = active = false

    def verifyC(store: SqlDataStore, actualDomain: ComponentEventDomain,
      actualRoot: DataStore.CollectionId): Consequence[Unit] =
      if (active && (Thread.currentThread() eq issuingThread) && (store eq provider) &&
          (actualDomain eq domain) && actualRoot == root) Consequence.unit
      else Consequence.configurationInvalid("Snapshot admission belongs to a different collection or expired lease")
  }

  private[cncf] final class ComponentDocumentWriterAdmission private[Subsystem] (
    private val provider: SqlDataStore,
    private val domain: ComponentEventDomain,
    private val root: DataStore.CollectionId,
    private val entry: DataStore.EntryId
  ) {
    private val _issuing_thread = Thread.currentThread()
    @volatile private var _active = true

    private[Subsystem] def close(): Unit = _active = false

    def verifyC(store: SqlDataStore, actualDomain: ComponentEventDomain,
      actualRoot: DataStore.CollectionId, actualEntry: DataStore.EntryId): Consequence[Unit] =
      if (_active && (Thread.currentThread() eq _issuing_thread) && (store eq provider) &&
          (actualDomain eq domain) && actualRoot == root && actualEntry == entry)
        Consequence.unit
      else Consequence.configurationInvalid("Document writer admission belongs to a different source or expired lease")
  }

  private[cncf] final class ComponentAggregateWriterAdmission private[Subsystem] (
    private val provider: SqlDataStore,
    private val domain: ComponentEventDomain,
    private val root: DataStore.CollectionId,
    val eventNames: Vector[String]
  ) {
    private val issuingThread = Thread.currentThread()

    def verifyC(
      store: SqlDataStore,
      actualDomain: ComponentEventDomain,
      actualRoot: DataStore.CollectionId,
      names: Vector[String]
    ): Consequence[Unit] =
      if ((store eq provider) && (actualDomain eq domain) && actualRoot == root &&
          eventNames == names && (Thread.currentThread() eq issuingThread)) Consequence.unit
      else Consequence.configurationInvalid("Component writer admission belongs to a different transaction owner")
  }

  import cats.syntax.all.*
  import org.goldenport.Consequence
  import org.goldenport.configuration.ResolvedConfiguration
  import org.goldenport.cncf.cli.RunMode

  private sealed trait CheckedOutput
  private object CheckedOutput {
    case object Disabled extends CheckedOutput
    final case class Enabled(scope: ExecutionContext.CheckedDataJsonScope) extends CheckedOutput
    final case class EnabledRejected(failure: Consequence[Unit]) extends CheckedOutput
  }

  private final case class ExecutionOutcome(
    result: Consequence[OperationResponse],
    metadata: RuntimeContext.ExecutionMetadata,
    executionresponse: Option[RuntimeContext.ExecutionResponseMetadata],
    route: Option[(Component, ServiceDefinition, OperationDefinition)],
    checkedoutput: CheckedOutput = CheckedOutput.Disabled
  )

  final case class WiredExecutionResult(
    request: Request,
    response: Response,
    glueApplied: Record
  )

  // Factories own a newly constructed Subsystem until they return it.  If
  // assembly/bootstrap work fails, release its logical binding first and then
  // terminalize the factory-owned SystemNode.
  private[cncf] def withStartupCleanup[A](subsystem: Subsystem)(f: => A): A =
    try {
      f
    } catch {
      case e: Throwable =>
        try {
          shutdownOwned(subsystem)
        } catch {
          case cleanup: Throwable => e.addSuppressed(cleanup)
        }
        throw e
    }

  private[cncf] def shutdownOwned(subsystem: Subsystem): Unit = {
    var failure: Option[Throwable] = None
    def _capture_(result: Consequence[_]): Unit = result match {
      case Consequence.Success(_) => ()
      case Consequence.Failure(conclusion) =>
        val throwable = conclusion.getException.getOrElse(new IllegalStateException(conclusion.show))
        failure match {
          case Some(primary) => primary.addSuppressed(throwable)
          case None => failure = Some(throwable)
        }
    }
    try {
      _capture_(subsystem.shutdownC())
    } finally {
      _capture_(subsystem.systemNode.shutdownC())
    }
    failure.foreach(throw _)
  }

  // Unused
  final case class Config(
    httpDriver: String,
    mode: RunMode
  )

  object Config {
    def from(conf: ResolvedConfiguration): Consequence[Config] = {
      val httpdriver =
        conf.get[String]("cncf.subsystem.http.driver").flatMap {
          case Some(value) => Consequence.success(value)
          case None        => Consequence.argumentMissing("cncf.subsystem.http.driver")
        }

      val mode =
        conf
          .get[String]("cncf.subsystem.mode")
          .map(_.getOrElse("normal"))
          .flatMap { value =>
            RunMode.from(value) match {
              case Some(runmode) => Consequence.success(runmode)
              case None          => Consequence.argumentInvalid(s"invalid run mode: ${value}")
            }
          }

      (httpdriver, mode).mapN(Config.apply)
    }
  }
}
