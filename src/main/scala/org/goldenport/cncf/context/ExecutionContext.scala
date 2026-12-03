package org.goldenport.cncf.context

import java.math.MathContext
import java.nio.charset.Charset
import java.time.{Clock, Instant, ZoneId}
import java.util.Locale
import scala.deprecatedName
import org.goldenport.context.{EntropyContext, EnvironmentContext as CoreEnvironmentContext, ExecutionContext as CoreExecutionContext, I18nContext, RandomContext, VirtualMachineContext}
import org.goldenport.id.{UniversalId as CoreUniversalId}
import org.goldenport.log.Logger
import org.goldenport.Consequence
import org.goldenport.cncf.component.Component
import org.goldenport.cncf.display.PresentationContextRuntime
import org.goldenport.cncf.action.{CommandExecutionMode, CommandExecutionPolicy}
import org.goldenport.cncf.config.{OperationMode, ResolvedParameters, RuntimeConfig}
import org.goldenport.cncf.http.{FakeHttpDriver, HttpDriver}
import org.goldenport.cncf.datastore.{DataStore, DataStoreSpace}
import org.goldenport.cncf.entity.EntityStoreSpace
import org.goldenport.cncf.entity.runtime.EntitySpace
import org.goldenport.cncf.unitofwork.UnitOfWork
import org.goldenport.cncf.unitofwork.UnitOfWorkOp
import org.goldenport.cncf.observability.{CallTreeContext, DslChokepointHook, ResourceAccessObservation, ResourceTreeAccessObservation}
import org.goldenport.cncf.operation.evaluation.{CorpusEvaluationCorrelation, ExperimentEvaluationCorrelation, OperationEvaluationAssignment, OperationEvaluationContext, OperationEvaluationOperationIdentity, OperationEvaluationSinkIdentity}
import org.goldenport.cncf.resource.{ResourceAccess, ResourceAccessTestProfile, ResourceTreeAccess}
import org.goldenport.cncf.workspace.WorkspaceExecutionAdmission
import cats.~>

/**
 * Runtime-only execution carrier and single entry point for action/component execution.
 * It exists only during runtime and MUST NOT contain application, system, or configuration state.
 * The core class carries platform-level assumptions, while ExecutionContext.CncfCore transports
 * CNCF-specific runtime state such as SecurityContext, ObservabilityContext, RuntimeContext, and JobContext.
 *
 * RuntimeContext governs execution behavior (UnitOfWork lifecycle, interpreters, commit/abort/dispose),
 * resolves HttpDriver and other execution resources via ScopeContext, and never defines execution targets.
 * ExecutionContext does not own scopes directly; runtime resolution flows ActionCall → ExecutionContext →
 * RuntimeContext → ScopeContext → HttpDriver.
 *
 * Explicit non-responsibilities include ApplicationContext (removed), SystemContext (removed), configuration
 * snapshots, and any persistent or boot-time state. Reintroducing those would be a design regression.
 *
 * Helpers such as create()/test() exist only for specs and demos to inject fake or in-memory RuntimeContext.
 * Production execution paths must supply real RuntimeContext instances.
 */
/*
 * @since   Dec. 21, 2025
 *  version Dec. 31, 2025
 *  version Jan. 20, 2026
 *  version Feb. 25, 2026
 *  version Apr. 25, 2026
 *  version May. 31, 2026
 *  version Jul. 31, 2026
 *  version Aug. 12, 2026
 *  version Oct. 31, 2026
 *  version Nov.  5, 2026
 * @version Dec.  3, 2026
 * @author  ASAMI, Tomoharu
 */
abstract class ExecutionContext
  extends CoreExecutionContext
  with ExecutionContext.CncfCore.Holder {

  /** Canonical core execution context value */
  def core: CoreExecutionContext.Core

  /** CNCF execution-context-specific value */
  private[cncf] def cncfCore: ExecutionContext.CncfCore

  def withScope(parent: ScopeContext): ExecutionContext

  def dataStoreSpace: DataStoreSpace = runtime.dataStoreSpace

  def entityStoreSpace: EntityStoreSpace = runtime.entityStoreSpace

  def entitySpace: EntitySpace = runtime.entitySpace

  override def resources: ResourceAccess =
    ResourceAccessObservation.observed(cncfCore.resources)(using this)

  /** Purpose acquisition borrows this call's existing observed provider and grants. */
  def readResource(
    reference: org.goldenport.cncf.resource.ResourceReference,
    limits: org.goldenport.cncf.resource.ResourceReadLimits
  ): Consequence[org.goldenport.cncf.resource.ResourceContent] =
    resources.read(reference, limits)

  def readResourceText(
    reference: org.goldenport.cncf.resource.ResourceReference,
    limits: org.goldenport.cncf.resource.ResourceReadLimits,
    charset: Option[java.nio.charset.Charset] = None
  ): Consequence[String] =
    resources.readText(reference, limits, charset)

  override def resourceTrees: ResourceTreeAccess =
    ResourceTreeAccessObservation.observed(cncfCore.resourceTrees)(using this)

  def isAggregateInternalRead: Boolean = cncfCore.scope.isAggregateInternalRead

  private[cncf] def workspaceExecutionAdmissionOption: Option[WorkspaceExecutionAdmission] =
    cncfCore.scope.workspaceExecutionAdmissionOption

  private[cncf] def resourceReadLimitsC: Consequence[org.goldenport.cncf.resource.ResourceReadLimits] =
    ExecutionContext._global_runtime_context(cncfCore.scope)
      .map(global => Consequence.success(global.config.resourceReadLimits))
      .getOrElse(Consequence.serviceUnavailable("Runtime resource read limits are unavailable"))

  def resourceTextPreflightScopeC: Consequence[org.goldenport.cncf.resource.ResourceTextPreflightScope] =
    resourceReadLimitsC.map(org.goldenport.cncf.resource.ResourceTextPreflight.scope)

  private[cncf] def resourceWriteLimitsC: Consequence[org.goldenport.cncf.resource.ResourceReadLimits] =
    ExecutionContext._global_runtime_context(cncfCore.scope)
      .map(global => Consequence.success(global.config.resourceWriteLimits))
      .getOrElse(Consequence.serviceUnavailable("Runtime resource write limits are unavailable"))

  def preflightResourceTextC(text: String): Consequence[org.goldenport.cncf.resource.ResourceTextPreflight] =
    resourceTextPreflightScopeC.flatMap(_.checkC(text))

  /** Pure preview of this admitted formatted call's actual transport bytes. */
  def checkedDataJsonTextC(response: org.goldenport.protocol.operation.OperationResponse): Consequence[String] =
    this match {
      case instance: ExecutionContext.Instance => instance.checkedDataJsonScope match {
        case Some(scope) =>
          val state = ExecutionContext.currentExecutionResponseState(this)
          val actual = runtime.executionMetadata
          val metadata = actual.copy(responseJobId = state.responseJobId.orElse(actual.responseJobId),
            debugJobId = state.debugJobId.orElse(actual.debugJobId))
          scope.textC(response, metadata, ExecutionContext.currentExecutionResponse(this))
        case None => Consequence.serviceUnavailable("Checked JSON output scope is unavailable")
      }
      case _ => Consequence.serviceUnavailable("Checked JSON output scope is unavailable")
    }

  lazy val transactionContext = TransactionContext(runtime)
}

object ExecutionContext {
  /** An immutable serializer selection only; never an execution or storage context. */
  private[cncf] final case class CheckedDataJsonScope(
    request: org.goldenport.protocol.Request,
    mode: org.goldenport.cncf.cli.RunMode,
    recordContext: RuntimeContext.Context,
    selection: org.goldenport.cncf.protocol.OperationResponseFormatter.DataJsonSelection,
    resourceScope: org.goldenport.cncf.resource.ResourceTextPreflightScope,
    lineSeparator: String
  ) {
    def prepareC(response: org.goldenport.protocol.operation.OperationResponse,
      metadata: RuntimeContext.ExecutionMetadata,
      executionResponse: Option[RuntimeContext.ExecutionResponseMetadata]): Consequence[org.goldenport.protocol.Response] =
      org.goldenport.cncf.protocol.OperationResponseFormatter.prepareDataJsonC(request, response, mode,
        metadata, executionResponse, recordContext, selection, resourceScope, lineSeparator)

    def textC(response: org.goldenport.protocol.operation.OperationResponse,
      metadata: RuntimeContext.ExecutionMetadata,
      executionResponse: Option[RuntimeContext.ExecutionResponseMetadata]): Consequence[String] =
      prepareC(response, metadata, executionResponse).flatMap {
        case org.goldenport.protocol.Response.Json(body) => Consequence.success(body + lineSeparator)
        case _ => Consequence.operationInvalid("checked-output-response-unsupported")
      }
  }

  private[cncf] def withCheckedDataJsonScopeC(context: ExecutionContext,
    scope: Option[CheckedDataJsonScope]): Consequence[ExecutionContext] = context match {
    case instance: Instance if scope.isEmpty && instance.checkedDataJsonScope.isEmpty => Consequence.success(instance)
    case instance: Instance => Consequence.success(instance.copy(checkedDataJsonScope = scope))
    case _ if scope.isEmpty => Consequence.success(context)
    case _ => Consequence.serviceUnavailable("Checked JSON output context is unavailable")
  }
  /**
    * Runtime namespace for CNCF-only extensions.
    */
  final case class CncfCore(
    scope: ScopeContext,
    security: SecurityContext,
    observability: ObservabilityContext,
    runtime: RuntimeContext,
    jobContext: org.goldenport.cncf.job.JobContext,
    framework: FrameworkParameter = FrameworkParameter(),
    idGeneration: IdGenerationContext = IdGenerationContext.default(IdGenerationContext.DEFAULT_NAMESPACE),
    executionControl: ExecutionControlContext = ExecutionControlContext.standard,
    tagSpaces: TagSpaceContext = TagSpaceContext.default,
    resources: ResourceAccess = ResourceAccess.unavailable,
    resourceTrees: ResourceTreeAccess = ResourceTreeAccess.unavailable,
    operationEvaluation: OperationEvaluationContext = OperationEvaluationContext.empty,
    presentationContext: Option[PresentationContextRuntime.Resolution] = None
  ) {
    def major: String = idGeneration.namespace.major
    def minor: String = idGeneration.namespace.minor
    def withScope(p: ScopeContext): CncfCore = copy(scope = p)
  }

  object CncfCore {
    trait Holder {
      private[cncf] def cncfCore: CncfCore

      def security: SecurityContext = cncfCore.security
      def observability: ObservabilityContext = cncfCore.observability
      def formatting: RuntimeContext.FormattingContext = cncfCore.runtime.context.formatting
      def scope: ScopeContext = cncfCore.scope
      def resolvedParameters: ResolvedParameters = cncfCore.runtime.resolvedParameters
      private[cncf] def runtime: RuntimeContext = cncfCore.runtime
      private[cncf] def operationMode: OperationMode = runtime.operationMode
      def unitOfWork: org.goldenport.cncf.unitofwork.UnitOfWork = runtime.unitOfWork
      def unitOfWorkInterpreter: UnitOfWorkOp ~> Consequence = runtime.unitOfWorkInterpreter
      def jobContext: org.goldenport.cncf.job.JobContext = cncfCore.jobContext
      def framework: FrameworkParameter = cncfCore.framework
      def idGeneration: IdGenerationContext = cncfCore.idGeneration
      def executionControl: ExecutionControlContext = cncfCore.executionControl
      def tagSpaces: TagSpaceContext = cncfCore.tagSpaces
      def resources: ResourceAccess = cncfCore.resources
      def resourceTrees: ResourceTreeAccess = cncfCore.resourceTrees
      def operationEvaluation: OperationEvaluationContext = cncfCore.operationEvaluation
      def presentationContext: Option[PresentationContextRuntime.Resolution] = cncfCore.presentationContext
      def major = cncfCore.major
      def minor = cncfCore.minor
    }
  }

  final case class TagSpaceContext(
    subsystem: Vector[String] = Vector.empty,
    component: Vector[String] = Vector.empty,
    user: Vector[String] = Vector.empty
  ) {
    def effective: Vector[String] =
      (subsystem ++ component ++ user).map(_.trim).filter(_.nonEmpty).distinct

    def withSubsystem(values: Vector[String]): TagSpaceContext =
      copy(subsystem = values)

    def withComponent(values: Vector[String]): TagSpaceContext =
      copy(component = values)

    def withUser(values: Vector[String]): TagSpaceContext =
      copy(user = values)
  }

  object TagSpaceContext {
    val default: TagSpaceContext = TagSpaceContext()
  }

  final case class FrameworkParameter(
    commandExecutionMode: Option[CommandExecutionMode] = None,
    commandExecutionPolicy: Option[CommandExecutionPolicy] = None,
    workingSetEnabled: Boolean = true,
    callTreeEnabled: Boolean = false,
    inlineCallTree: Boolean = false,
    traceJob: Boolean = false,
    saveCallTree: Boolean = false,
    dslChokepointHooks: Option[Vector[DslChokepointHook]] = None,
    executionInvocationKey: Option[String] = None
  )

  /**
    * Standard CNCF ExecutionContext implementation.
    *
    * Used by Engine, servers, CLI, and tests inside CNCF.
    */
  final class Instance private[ExecutionContext] (
    val core: CoreExecutionContext.Core,
    private[cncf] val cncfCore: CncfCore,
    private[cncf] val checkedDataJsonScope: Option[CheckedDataJsonScope]
  ) extends ExecutionContext {
    def this(core: CoreExecutionContext.Core, cncfCore: CncfCore) = this(core, cncfCore, None)
    private[cncf] var executionResponseCell: ExecutionResponseCell =
      ExecutionResponseCell.empty

    def withScope(p: ScopeContext): Instance = {
      copy(cncfCore = cncfCore.withScope(p))
    }

    private[cncf] def copy(
      core: CoreExecutionContext.Core = this.core,
      cncfCore: CncfCore = this.cncfCore,
      checkedDataJsonScope: Option[CheckedDataJsonScope] = this.checkedDataJsonScope
    ): Instance = {
      val copied = new Instance(core, cncfCore, checkedDataJsonScope)
      copied.executionResponseCell = executionResponseCell
      copied
    }
  }

  object Instance {
    private[cncf] def apply(
      core: CoreExecutionContext.Core,
      cncfCore: CncfCore
    ): Instance =
      new Instance(core, cncfCore)
  }

  /**
    * Mutable response transport state is deliberately owned by one execution
    * context lineage rather than RuntimeContext diagnostics.  Ordinary context
    * transforms share this cell; an asynchronous Job receives a fresh cell.
    */
  private[cncf] final case class ExecutionResponseState(
    responseJobId: Option[String] = None,
    debugJobId: Option[String] = None,
    response: Option[RuntimeContext.ExecutionResponseMetadata] = None
  )

  private[cncf] final class ExecutionResponseCell private (
    private var _value: ExecutionResponseState
  ) {
    def clear(): Unit = synchronized {
      _value = ExecutionResponseState()
    }

    def note(value: RuntimeContext.ExecutionResponseMetadata): Unit = synchronized {
      _value = _value.copy(response = Some(value))
    }

    def noteResponseJobId(value: String): Unit = synchronized {
      _value = _value.copy(responseJobId = Some(value))
    }

    def noteDebugJobId(value: String): Unit = synchronized {
      _value = _value.copy(debugJobId = Some(value))
    }

    def snapshot(): ExecutionResponseState = synchronized {
      _value
    }

    def restore(value: ExecutionResponseState): Unit = synchronized {
      _value = value
    }
  }

  private[cncf] object ExecutionResponseCell {
    def empty: ExecutionResponseCell = new ExecutionResponseCell(ExecutionResponseState())
  }

  private[cncf] def clearExecutionResponse(ctx: ExecutionContext): Unit =
    ctx match {
      case i: Instance => i.executionResponseCell.clear()
      case _ => ()
    }

  private[cncf] def noteExecutionResponse(
    ctx: ExecutionContext,
    response: RuntimeContext.ExecutionResponseMetadata
  ): Unit =
    ctx match {
      case i: Instance => i.executionResponseCell.note(response)
      case _ => ()
    }

  private[cncf] def noteResponseJobId(
    ctx: ExecutionContext,
    jobid: String
  ): Unit =
    ctx match {
      case i: Instance =>
        i.executionResponseCell.noteResponseJobId(jobid)
        i.runtime.noteResponseJobId(jobid) // legacy diagnostics projection only
      case _ => ()
    }

  private[cncf] def noteDebugJobId(
    ctx: ExecutionContext,
    jobid: String
  ): Unit =
    ctx match {
      case i: Instance =>
        i.executionResponseCell.noteDebugJobId(jobid)
        i.runtime.noteDebugJobId(jobid) // legacy diagnostics projection only
      case _ => ()
    }

  private[cncf] def snapshotExecutionResponse(
    ctx: ExecutionContext
  ): ExecutionResponseState =
    ctx match {
      case i: Instance => i.executionResponseCell.snapshot()
      case _ => ExecutionResponseState()
    }

  private[cncf] def restoreExecutionResponse(
    ctx: ExecutionContext,
    snapshot: ExecutionResponseState
  ): Unit =
    ctx match {
      case i: Instance => i.executionResponseCell.restore(snapshot)
      case _ => ()
    }

  private[cncf] def currentExecutionResponse(
    ctx: ExecutionContext
  ): Option[RuntimeContext.ExecutionResponseMetadata] =
    snapshotExecutionResponse(ctx).response

  private[cncf] def currentExecutionResponseState(
    ctx: ExecutionContext
  ): ExecutionResponseState =
    snapshotExecutionResponse(ctx)

  /** Derives an asynchronous new-Job context with independent response, diagnostic and evaluation ownership. */
  private[cncf] def withFreshExecutionResponseCell(
    ctx: ExecutionContext
  ): ExecutionContext =
    ctx match {
      case i: Instance =>
        val copied = i.copy()
        copied.executionResponseCell = ExecutionResponseCell.empty
        _rebind_runtime_context(copied)
      case _ => ctx
    }

  def create(): ExecutionContext =
    _create(
      SecurityContext.Privilege.User,
      IdGenerationContext.default(IdGenerationContext.DEFAULT_NAMESPACE, RuntimeConfig.DEFAULT_EXECUTION_CLOCK.clock),
      RuntimeConfig.DEFAULT_EXECUTION_CLOCK.clock
    )

  def create(clock: Clock): ExecutionContext =
    _create(
      SecurityContext.Privilege.User,
      IdGenerationContext.default(IdGenerationContext.DEFAULT_NAMESPACE, clock),
      clock
    )

  def create(
    privilege: SecurityContext.Privilege
  ): ExecutionContext =
    _create(
      privilege,
      IdGenerationContext.default(IdGenerationContext.DEFAULT_NAMESPACE, RuntimeConfig.DEFAULT_EXECUTION_CLOCK.clock),
      RuntimeConfig.DEFAULT_EXECUTION_CLOCK.clock
    )

  private def _create(
    privilege: SecurityContext.Privilege,
    idgeneration: IdGenerationContext,
    clock: Clock
  ): ExecutionContext = {
    val core = _core(clock)
    val security = _security_context(privilege)
    val observability = _observability_context(core)
    lazy val runtime: RuntimeContext = _test_runtime_context(() => context, observability) // TODO
    lazy val context: ExecutionContext = Instance(
      core = core,
      cncfCore = CncfCore(
        runtime,
        security = security,
        observability = observability,
        runtime = runtime,
        jobContext = org.goldenport.cncf.job.JobContext.empty,
        idGeneration = idgeneration
      )
    )
    context
  }

  def create(runtime: RuntimeContext): ExecutionContext =
    create(runtime, runtime)

  def create(scope: ScopeContext, runtime: RuntimeContext): ExecutionContext = {
    val basecore = _core(_execution_clock(scope))
    val binding = _execution_profile_binding(runtime).orElse(_execution_profile_binding(scope))
    val core = binding.map(_core_with_profile(basecore, _)).getOrElse(basecore)
    val security = _security_context(SecurityContext.Privilege.User)
    val observability = _observability_context(core)
    val idgeneration = binding.map(_.idGeneration).getOrElse(_id_generation_context(scope))
    val executioncontrol = binding.map(_.control).getOrElse(ExecutionControlContext.standard)
    lazy val context: ExecutionContext = Instance(
      core = core,
      cncfCore = CncfCore(
        runtime,
        security = security,
        observability = observability,
        runtime = runtime,
        jobContext = org.goldenport.cncf.job.JobContext.empty,
        idGeneration = idgeneration,
        executionControl = executioncontrol,
        resources = _resource_access(scope),
        resourceTrees = _resource_tree_access(scope)
      )
    )
    context
  }

  def create(
    namespace: IdGenerationContext.IdNamespace
  ): ExecutionContext =
    _create(
      SecurityContext.Privilege.User,
      IdGenerationContext.default(namespace, RuntimeConfig.DEFAULT_EXECUTION_CLOCK.clock),
      RuntimeConfig.DEFAULT_EXECUTION_CLOCK.clock
    )

  def create(
    namespace: IdGenerationContext.IdNamespace,
    clock: Clock
  ): ExecutionContext =
    _create(
      SecurityContext.Privilege.User,
      IdGenerationContext.default(namespace, clock),
      clock
    )

  /**
    * Test and Executable Spec ExecutionContext.
    *
    * - For tests and Executable Specs only.
    * - Observability / trace will be injected here in the future.
    * - This is distinct from prod / cli / http contexts.
    */
//  def test(component: Component): ExecutionContext =
  def test(): ExecutionContext =
    create()

  def test(
    privilege: SecurityContext.Privilege
  ): ExecutionContext =
    create(privilege)

  def withJobContext(
    ctx: ExecutionContext,
    @deprecatedName("jobContext", "0.5.1") jobcontext: org.goldenport.cncf.job.JobContext
  ): ExecutionContext = ctx match {
    case i: Instance =>
      i.copy(
        cncfCore = i.cncfCore.copy(jobContext = jobcontext)
      )
    case _ =>
      ctx
  }

  def withRuntimeContext(
    ctx: ExecutionContext,
    runtime: RuntimeContext
  ): ExecutionContext = ctx match {
    case i: Instance =>
      val binding = _execution_profile_binding(runtime)
      val idgeneration = binding.map(_.idGeneration).getOrElse(_id_generation_context_for_rebound(i.cncfCore.idGeneration, runtime))
      val core = binding.map(_core_with_profile(i.core, _)).getOrElse(_core_for_rebound(i.core, runtime))
      val executioncontrol = binding.map(_.control).getOrElse(i.cncfCore.executionControl)
      val scope = _operation_evaluation_scope_for_rebound(i.cncfCore.scope, runtime)
      i.copy(
        core = core,
        cncfCore = i.cncfCore.copy(
          scope = scope,
          runtime = runtime,
          idGeneration = idgeneration,
          executionControl = executioncontrol
        )
      )
    case _ =>
      ctx
  }

  def withFreshUnitOfWorkContext(ctx: ExecutionContext): Consequence[ExecutionContext] =
    ctx match {
      case instance: Instance => Consequence.success(_rebind_runtime_context(instance))
      case _ => Consequence.operationInvalid("execution-context-uow-rebind-unsupported")
    }

  private[cncf] def withManagedDataStoreC[A](
    context: ExecutionContext,
    store: DataStore
  )(operation: ExecutionContext => Consequence[A]): Consequence[A] = context match {
    case instance: Instance =>
      val space = new DataStoreSpace().useDataStore(store)
      lazy val scoped: Instance = instance.copy(cncfCore = instance.cncfCore.copy(
        runtime = instance.runtime._with_managed_datastore_context(scoped, space)
      ))
      var cleanup = Consequence.unit
      val result = try Consequence.run(operation(scoped))
      finally cleanup = scoped.unitOfWork.dispose()
      result.zipWith(cleanup)((value, _) => value)
    case _ => Consequence.operationInvalid("execution-context-datastore-rebind-unsupported")
  }

  private[cncf] def withActionScope(
    ctx: ExecutionContext,
    scope: ScopeContext
  ): ExecutionContext = ctx match {
    case instance: Instance =>
      lazy val active: Instance = instance.copy(
        cncfCore = instance.cncfCore.copy(
          scope = scope,
          runtime = ctx.runtime._with_action_unit_of_work_context(active, scope)
        )
      )
      active
    case _ =>
      ctx.withScope(scope)
  }

  private def _with_runtime_context_preserving_execution_profile(
    ctx: ExecutionContext,
    runtime: RuntimeContext
  ): ExecutionContext = ctx match {
    case i: Instance =>
      val scope = _operation_evaluation_scope_for_rebound(i.cncfCore.scope, runtime)
      i.copy(
        cncfCore = i.cncfCore.copy(
          scope = scope,
          runtime = runtime
        )
      )
    case _ =>
      ctx
  }

  private def _operation_evaluation_scope_for_rebound(
    source: ScopeContext,
    runtime: RuntimeContext
  ): ScopeContext = {
    val rebound = source.operationEvaluationCrossSinkPolicyOption
      .map(ScopeContext.withOperationEvaluationCrossSinkPolicy(runtime, _))
      .getOrElse(runtime)
    source.presentationContextResolverOption
      .map(ScopeContext.withPresentationContextResolver(rebound, _))
      .getOrElse(rebound)
  }

  def withExecutionInvocation(
    ctx: ExecutionContext,
    operationselector: String,
    explicitkey: Option[String] = None
  ): ExecutionContext = ctx match {
    case i: Instance =>
      val selectedkey = explicitkey.orElse(i.cncfCore.framework.executionInvocationKey)
      _global_runtime_context(i.cncfCore.runtime) match {
        case Some(global) =>
          val binding = global.executionProfileRuntime.nextBinding(operationselector, selectedkey)
          _rebind_runtime_context(i.copy(
            core = _core_with_profile(i.core, binding),
            cncfCore = i.cncfCore.copy(
              idGeneration = binding.idGeneration,
              executionControl = binding.control
            )
          ), sharemetadata = true)
        case None =>
          i
      }
    case _ =>
      ctx
  }

  def withExplicitExecutionInvocationKey(
    ctx: ExecutionContext,
    key: String
  ): ExecutionContext = ctx match {
    case i: Instance =>
      i.copy(cncfCore = i.cncfCore.copy(
        framework = i.cncfCore.framework.copy(executionInvocationKey = Some(key))
      ))
    case _ =>
      ctx
  }

  def withIdGenerationContext(
    ctx: ExecutionContext,
    @deprecatedName("idGeneration", "0.5.1") idgeneration: IdGenerationContext
  ): ExecutionContext = ctx match {
    case i: Instance =>
      i.copy(
        cncfCore = i.cncfCore.copy(
          idGeneration = idgeneration
        )
      )
    case _ =>
      ctx
  }

  def withTagSpaces(
    ctx: ExecutionContext,
    @deprecatedName("tagSpaces", "0.5.1") tagspaces: TagSpaceContext
  ): ExecutionContext = ctx match {
    case i: Instance =>
      i.copy(
        cncfCore = i.cncfCore.copy(
          tagSpaces = tagspaces
        )
      )
    case _ =>
      ctx
  }

  def prepareOperationEvaluation(
    ctx: ExecutionContext,
    operation: OperationEvaluationOperationIdentity,
    corpus: Option[CorpusEvaluationCorrelation] = None,
    experiment: Option[ExperimentEvaluationCorrelation] = None,
    assignment: Option[OperationEvaluationAssignment] = None
  ): Consequence[ExecutionContext] =
    ctx.cncfCore.operationEvaluation
      .prepareC(operation, ctx.clock.instant(), ctx.idGeneration, corpus, experiment, assignment)
      .map(withOperationEvaluation(ctx, _))

  def beginOperationEvaluationAttempt(
    ctx: ExecutionContext
  ): Consequence[ExecutionContext] =
    ctx.cncfCore.operationEvaluation
      .beginAttemptC(ctx.clock.instant(), ctx.idGeneration, ctx)
      .map(withOperationEvaluation(ctx, _))

  def admitOperationEvaluation(
    ctx: ExecutionContext,
    corpus: Option[CorpusEvaluationCorrelation],
    experiment: Option[ExperimentEvaluationCorrelation],
    assignment: Option[OperationEvaluationAssignment]
  ): Consequence[ExecutionContext] =
    ctx.cncfCore.operationEvaluation
      .admitC(corpus, experiment, assignment)
      .map(withOperationEvaluation(ctx, _))

  def withActiveOperationEvaluationSink(
    ctx: ExecutionContext,
    sink: OperationEvaluationSinkIdentity
  ): Consequence[ExecutionContext] =
    ctx.cncfCore.operationEvaluation.enterSinkC(sink).map(withOperationEvaluation(ctx, _))

  def withOperationEvaluation(
    ctx: ExecutionContext,
    evaluation: OperationEvaluationContext
  ): ExecutionContext = ctx match {
    case i: Instance =>
      i.copy(cncfCore = i.cncfCore.copy(operationEvaluation = evaluation))
    case _ =>
      ctx
  }

  private[cncf] def _with_presentation_context(
    ctx: ExecutionContext,
    presentationcontext: Option[PresentationContextRuntime.Resolution]
  ): ExecutionContext = ctx match {
    case instance: Instance =>
      instance.copy(cncfCore = instance.cncfCore.copy(presentationContext = presentationcontext))
    case _ => ctx
  }

  def withResourceAccess(
    ctx: ExecutionContext,
    resources: ResourceAccess
  ): ExecutionContext = ctx match {
    case i: Instance =>
      i.copy(
        cncfCore = i.cncfCore.copy(resources = resources)
      )
    case _ =>
      ctx
  }

  def withResourceAccessTestProfile(
    ctx: ExecutionContext,
    profile: ResourceAccessTestProfile
  ): ExecutionContext =
    withResourceAccess(ctx, profile.resourceAccess)

  def withResourceTreeAccess(
    ctx: ExecutionContext,
    @deprecatedName("resourceTrees", "0.5.1") resourcetrees: ResourceTreeAccess
  ): ExecutionContext = ctx match {
    case i: Instance =>
      i.copy(
        cncfCore = i.cncfCore.copy(resourceTrees = resourcetrees)
      )
    case _ =>
      ctx
  }

  def withRuntimeContextContext(
    ctx: ExecutionContext,
    context: RuntimeContext.Context
  ): ExecutionContext =
    withRuntimeContext(ctx, ctx.runtime.withContext(context))

  def withFormatting(
    ctx: ExecutionContext,
    formatting: RuntimeContext.FormattingContext
  ): ExecutionContext =
    withRuntimeContextContext(ctx, ctx.runtime.context.copy(formatting = formatting))

  def withLocale(
    ctx: ExecutionContext,
    locale: Locale
  ): ExecutionContext = ctx match {
    case instance: Instance =>
      instance.copy(core = instance.core.copy(locale = locale))
    case _ =>
      ctx
  }

  def withFrameworkCommandExecutionMode(
    ctx: ExecutionContext,
    mode: CommandExecutionMode
  ): ExecutionContext = ctx match {
    case i: Instance =>
      i.copy(
        cncfCore = i.cncfCore.copy(
          framework = i.cncfCore.framework.copy(
            commandExecutionMode = Some(mode)
          )
        )
      )
    case _ =>
      ctx
  }

  def withFrameworkCommandExecutionPolicy(
    ctx: ExecutionContext,
    policy: CommandExecutionPolicy
  ): ExecutionContext = ctx match {
    case i: Instance =>
      i.copy(
        cncfCore = i.cncfCore.copy(
          framework = i.cncfCore.framework.copy(
            commandExecutionPolicy = Some(policy)
          )
        )
      )
    case _ =>
      ctx
  }

  def withFrameworkWorkingSetEnabled(
    ctx: ExecutionContext,
    enabled: Boolean
  ): ExecutionContext = ctx match {
    case i: Instance =>
      i.copy(
        cncfCore = i.cncfCore.copy(
          framework = i.cncfCore.framework.copy(
            workingSetEnabled = enabled
          )
        )
      )
    case _ =>
      ctx
  }

  def withFrameworkCallTreeEnabled(
    ctx: ExecutionContext,
    enabled: Boolean
  ): ExecutionContext = ctx match {
    case i: Instance =>
      val observability = i.cncfCore.observability.copy(
        callTreeContext = if (enabled) CallTreeContext.enabled else CallTreeContext.Disabled
      )
      _rebind_runtime_context(i.copy(
        cncfCore = i.cncfCore.copy(
          observability = observability,
          framework = i.cncfCore.framework.copy(
            callTreeEnabled = enabled
          )
        )
      ))
    case _ =>
      ctx
  }

  def withFrameworkInlineCallTreeEnabled(
    ctx: ExecutionContext,
    enabled: Boolean
  ): ExecutionContext = ctx match {
    case i: Instance =>
      val observability =
        if (enabled && !i.cncfCore.observability.callTreeContext.isEnabled)
          i.cncfCore.observability.copy(callTreeContext = CallTreeContext.enabled)
        else
          i.cncfCore.observability
      _rebind_runtime_context(i.copy(
        cncfCore = i.cncfCore.copy(
          observability = observability,
          framework = i.cncfCore.framework.copy(
            callTreeEnabled = i.cncfCore.framework.callTreeEnabled || enabled,
            inlineCallTree = enabled
          )
        )
      ))
    case _ =>
      ctx
  }

  def withFrameworkTraceJobEnabled(
    ctx: ExecutionContext,
    enabled: Boolean
  ): ExecutionContext = ctx match {
    case i: Instance =>
      val observability =
        if (enabled && !i.cncfCore.observability.callTreeContext.isEnabled)
          i.cncfCore.observability.copy(callTreeContext = CallTreeContext.enabled)
        else
          i.cncfCore.observability
      _rebind_runtime_context(i.copy(
        cncfCore = i.cncfCore.copy(
          observability = observability,
          framework = i.cncfCore.framework.copy(
            callTreeEnabled = i.cncfCore.framework.callTreeEnabled || enabled,
            traceJob = enabled
          )
        )
      ))
    case _ =>
      ctx
  }

  def withFrameworkSaveCallTreeEnabled(
    ctx: ExecutionContext,
    enabled: Boolean
  ): ExecutionContext = ctx match {
    case i: Instance =>
      val observability =
        if (enabled && !i.cncfCore.observability.callTreeContext.isEnabled)
          i.cncfCore.observability.copy(callTreeContext = CallTreeContext.enabled)
        else
          i.cncfCore.observability
      _rebind_runtime_context(i.copy(
        cncfCore = i.cncfCore.copy(
          observability = observability,
          framework = i.cncfCore.framework.copy(
            callTreeEnabled = i.cncfCore.framework.callTreeEnabled || enabled,
            saveCallTree = enabled
          )
        )
      ))
    case _ =>
      ctx
  }

  private def _rebind_runtime_context(
    ctx: Instance,
    sharemetadata: Boolean = false
  ): ExecutionContext = {
    lazy val rebound: ExecutionContext =
      _with_runtime_context_preserving_execution_profile(
        ctx,
        if (sharemetadata)
          ctx.runtime._with_action_unit_of_work_context(rebound, ctx.scope)
        else
          ctx.runtime.withUnitOfWorkContext(rebound, ctx.runtime.toToken)
      )
    rebound
  }

  def withFrameworkDslChokepointHooks(
    ctx: ExecutionContext,
    hooks: Vector[DslChokepointHook]
  ): ExecutionContext = ctx match {
    case i: Instance =>
      i.copy(
        cncfCore = i.cncfCore.copy(
          framework = i.cncfCore.framework.copy(
            dslChokepointHooks = Some(hooks)
          )
        )
      )
    case _ =>
      ctx
  }

  def withSecurityContext(
    ctx: ExecutionContext,
    security: SecurityContext
  ): ExecutionContext = ctx match {
    case i: Instance =>
      _rebind_runtime_context(i.copy(
        cncfCore = i.cncfCore.copy(security = security)
      ))
    case _ =>
      ctx
  }

  /** Attach opaque invocation routing inside an already executing Operation.
    * Keep its actual UoW, response lineage, actor and authentication attributes.
    * This is not authentication, a resource owner or a new execution context.
    */
  def withRoutingSessionIdentity(ctx: ExecutionContext,
    sessionIdentity: String): Consequence[ExecutionContext] = ctx match {
    case value: Instance =>
      val session = value.security.session.getOrElse(SessionContext()).copy(sessionId = Some(sessionIdentity))
      val security = value.security.copy(session = Some(session))
      org.goldenport.cncf.security.SecurityAuthenticationProvenance.inherit(value.security, security)
      Consequence.success(value.copy(cncfCore = value.cncfCore.copy(
        security = security)))
    case _ => Consequence.configurationInvalid("Invocation context cannot carry session routing")
  }

  def withAggregateInternalRead(
    ctx: ExecutionContext,
    enabled: Boolean
  ): ExecutionContext =
    ctx.withScope(ScopeContext.withAggregateInternalRead(ctx.cncfCore.scope, enabled))

  def withObservabilityContext(
    ctx: ExecutionContext,
    observability: ObservabilityContext
  ): ExecutionContext = ctx match {
    case i: Instance =>
      i.copy(
        cncfCore = i.cncfCore.copy(observability = observability)
      )
    case _ =>
      ctx
  }

  private def _id_generation_context(
    scope: ScopeContext
  ): IdGenerationContext =
    IdGenerationContext.default(_id_namespace(scope), _execution_clock(scope))

  private def _id_namespace(
    scope: ScopeContext
  ): IdGenerationContext.IdNamespace =
    _global_runtime_context(scope)
      .map(_.config.idNamespace)
      .getOrElse(IdGenerationContext.DEFAULT_NAMESPACE)

  private def _execution_clock(
    scope: ScopeContext
  ): Clock =
    _execution_clock_option(scope)
      .getOrElse(RuntimeConfig.DEFAULT_EXECUTION_CLOCK.clock)

  private def _execution_clock_option(
    scope: ScopeContext
  ): Option[Clock] =
    _global_runtime_context(scope)
      .map(_.config.executionClock.clock)

  private def _core_for_rebound(
    current: CoreExecutionContext.Core,
    runtime: RuntimeContext
  ): CoreExecutionContext.Core =
    _execution_profile_binding(runtime)
      .map(_core_with_profile(current, _))
      .orElse(_execution_clock_option(runtime).map(clock => _core_with_clock(current, clock)))
      .getOrElse(current)

  private def _core_with_profile(
    current: CoreExecutionContext.Core,
    binding: ExecutionProfileBinding
  ): CoreExecutionContext.Core =
    binding.environmentAssumptions.apply_to(current, binding.clock).copy(
      random = binding.random,
      entropy = binding.entropy
    )

  private def _core_with_clock(
    current: CoreExecutionContext.Core,
    clock: Clock
  ): CoreExecutionContext.Core = {
    val vm = current.vm match {
      case instant: VirtualMachineContext.Instant =>
        instant.copy(core = instant.core.copy(clock = clock))
      case other => other
    }
    current.copy(vm = vm, clock = clock)
  }

  private def _id_generation_context_for_rebound(
    current: IdGenerationContext,
    runtime: RuntimeContext
  ): IdGenerationContext =
    _execution_profile_binding(runtime)
      .map(_.idGeneration)
      .getOrElse(current)

  private def _execution_profile_binding(
    scope: ScopeContext
  ): Option[ExecutionProfileBinding] =
    _global_runtime_context(scope).map(_.executionProfileRuntime.baseBinding)

  private def _global_runtime_context(
    scope: ScopeContext
  ): Option[GlobalRuntimeContext] =
    scope match {
      case x: GlobalRuntimeContext => Some(x)
      case other => other.parent.flatMap(_global_runtime_context)
    }

  private def _resource_access(
    scope: ScopeContext
  ): ResourceAccess =
    _global_runtime_context(scope)
      .map { global =>
        ResourceAccess.standard(
          global.config.resourceUrlPolicy,
          global.config.textusUrnResourcePolicy,
          global.config.urnResourceProviders,
          global.httpDriver,
          global.config.resourceReadLimits
        )
      }
      .getOrElse(ResourceAccess.unavailable)

  private def _resource_tree_access(
    scope: ScopeContext
  ): ResourceTreeAccess =
    _global_runtime_context(scope)
      .map(global => ResourceTreeAccess.local(global.config.resourceTreePolicy))
      .getOrElse(ResourceTreeAccess.unavailable)

  private def _core(clock: Clock): CoreExecutionContext.Core =
    CoreExecutionContext.Core(
      environment = CoreEnvironmentContext.local(),
      vm = VirtualMachineContext.Instant(
        VirtualMachineContext.Core(
          clock = clock,
          timezone = ZoneId.of("UTC"),
          encoding = Charset.forName("UTF-8"),
          lineSeparator = "\n",
          mathContext = MathContext.DECIMAL64,
          environmentVariables = Map.empty,
          resourceBundleBaseNames = Nil,
          resourceBundleLocales = Nil,
          resourceBundleResolutionOrder = Nil
        )
      ),
      i18n = I18nContext.Instant(
        I18nContext.Core(
          textNormalizationPolicy = "default",
          textComparisonPolicy = "default",
          dateTimeFormatPolicy = "default",
          locale = Some(Locale.ROOT)
        )
      ),
      locale = Locale.ROOT,
      timezone = ZoneId.of("UTC"),
      encoding = Charset.forName("UTF-8"),
      clock = clock,
      math = MathContext.DECIMAL64,
      random = RandomContext.from("fixed"),
      entropy = EntropyContext.deterministic("cncf-test"),
      logger = TestLogger
    )

  private def _security_context(
    privilege: SecurityContext.Privilege
  ): SecurityContext =
    SecurityContext(
      principal = new TestPrincipal(privilege),
      capabilities = privilege.capabilities,
      level = privilege.level,
      subjectKind = privilege.subjectKind
    )

  private def _observability_context(
    core: CoreExecutionContext.Core
  ): ObservabilityContext =
    ObservabilityContext(
      traceId = TraceId("test", "runtime"),
      spanId = None,
      correlationId = Some(CorrelationId("test", "runtime")),
      sagaId = None
    )

  private def _test_runtime_context(
    context: () => ExecutionContext,
    observability: ObservabilityContext
  ): RuntimeContext = {
    val driver = FakeHttpDriver.okText("nop")
    val consequenceinterpreter = new (UnitOfWorkOp ~> Consequence) {
      def apply[A](fa: UnitOfWorkOp[A]): Consequence[A] =
        throw new UnsupportedOperationException("unitOfWorkInterpreter is not used in test context")
    }
    new RuntimeContext(
      core = RuntimeContext.core(
        name = "execution-context-test",
        parent = None,
        observabilitycontext = observability,
        httpdriveroption = Some(driver),
        datastore = Some(DataStoreContext(DataStoreSpace.default())),
        entitystore = Some(
          EntityStoreContext(
            EntityStoreSpace.create(
              org.goldenport.configuration.ResolvedConfiguration(
                org.goldenport.configuration.Configuration.empty,
                org.goldenport.configuration.ConfigurationTrace.empty
              )
            )
          )
        ),
        entityspace = Some(EntitySpaceContext(new EntitySpace()))
      ),
      unitofworksupplier = () => new UnitOfWork(context()),
      unitofworkinterpreterfn = consequenceinterpreter,
      commitaction = uow => {
        val _ = uow.commit()
        ()
      },
      abortaction = uow => {
        val _ = uow.rollback()
        ()
      },
      disposeaction = _ => (),
      token = "execution-context-test"
    )
  }

  private final class TestPrincipal(
    privilege: SecurityContext.Privilege
  ) extends Principal {
    def id: PrincipalId = privilege.principalId
    def attributes: Map[String, String] = privilege.attributes
  }

  private object TestLogger extends Logger {
    def trace(message: => String): Unit = {}
    def debug(message: => String): Unit = {}
    def info(message: => String): Unit = {}
    def warn(message: => String): Unit = {}
    def error(message: => String): Unit = {}
    def error(cause: Throwable, message: => String): Unit = {}
    def fatal(message: => String): Unit = {}
    def fatal(cause: Throwable, message: => String): Unit = {}
  }
}

final case class ExecutionContextId(
  major: String,
  minor: String,
  timestamp: Option[Instant] = None,
  entropy: Option[String] = None
) extends CoreUniversalId(major, minor, "execution_context", timestamp, entropy)

object ExecutionContextId {
  def generate(): ExecutionContextId =
    ExecutionContextId("cncf", "execution_context") // TODO

  def create(
    purpose: String,
    timestamp: Instant
  )(using ctx: ExecutionContext): ExecutionContextId =
    create(purpose, timestamp, ctx.idGeneration)

  def create(
    purpose: String,
    timestamp: Instant,
    idgeneration: IdGenerationContext
  ): ExecutionContextId =
    ExecutionContextId(
      major = idgeneration.namespace.major,
      minor = idgeneration.namespace.minor,
      timestamp = Some(timestamp),
      entropy = Some(idgeneration.opaqueId(s"execution-context.$purpose"))
    )
}
