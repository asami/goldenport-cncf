package org.goldenport.cncf.job

import java.time.{Clock, Duration, Instant, ZoneOffset}
import java.util.concurrent.atomic.AtomicInteger
import scala.collection.mutable.ArrayBuffer
import org.goldenport.{Conclusion, Consequence}
import org.goldenport.cncf.action.{ActionCall, ActionEngine, QueryAction}
import org.goldenport.cncf.component.{Component, ComponentId, ComponentInit, ComponentInstanceId, ComponentOrigin}
import org.goldenport.cncf.context.{ExecutionContext, IdGenerationContext, ScopeContext}
import org.goldenport.cncf.operation.evaluation.{CorpusCaseReference, CorpusEvaluationCorrelation, CorpusRevisionReference, ExperimentArmReference, ExperimentEvaluationCorrelation, ExperimentReference, ExperimentRunReference, OperationEvaluationActionTask, OperationEvaluationAssignment, OperationEvaluationAttemptCapture, OperationEvaluationCorrelation, OperationEvaluationCrossSinkPolicy, OperationEvaluationCrossSinkRoute, OperationEvaluationDeliveryRuntime, OperationEvaluationName, OperationEvaluationOperationIdentity, OperationEvaluationSinkIdentity, OperationEvaluationStartFact, OperationEvaluationTerminalFact, OperationEvaluationText}
import org.goldenport.cncf.spi.evaluation.{CorpusEvaluationSinkSocket, DeterministicCorpusEvaluationSink}
import org.goldenport.cncf.testutil.TestComponentFactory
import org.goldenport.conclusion.Disposition
import org.goldenport.protocol.{Protocol, Request}
import org.goldenport.protocol.operation.OperationResponse
import org.scalatest.GivenWhenThen
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

/*
 * Executable specification for operation-evaluation correlation across Job attempts.
 *
 * @since   Jul. 23, 2026
 *  version Aug. 11, 2026
 * @version Oct. 31, 2026
 * @author  ASAMI, Tomoharu
 */
@org.scalatest.DoNotDiscover
final class OperationEvaluationJobContextSpec
    extends AnyWordSpec
    with Matchers
    with GivenWhenThen
    with JobEngineTestFixture {
  private val _instant = Instant.parse("2026-07-23T14:00:00Z")

  "Operation evaluation Job correlation" should {
    "retain logical execution identity and renew attempt identity after retry rehydration" in {
      Given("a delayed-retry Job submitted with one prepared logical invocation")
      val state = InMemoryJobEngine.State()
      val schedule = InMemoryJobEngine.RetrySchedule(Vector(Duration.ofMillis(60L)))
      val clock = new ManualJobTimeSource(_instant)
      val timer1 = new InMemoryJobEngine.ManualJobTimer(clock)
      val attempts = new AtomicInteger(0)
      val correlations = ArrayBuffer.empty[OperationEvaluationCorrelation]
      val activesinks = ArrayBuffer.empty[Vector[OperationEvaluationSinkIdentity]]
      val assignments = ArrayBuffer.empty[Option[OperationEvaluationAssignment]]
      val policies = ArrayBuffer.empty[OperationEvaluationCrossSinkPolicy]
      val task = CorrelationTask(
        attempts = attempts,
        correlations = correlations,
        activesinks = activesinks,
        assignments = assignments,
        policies = policies
      )
      val operation = _success(OperationEvaluationOperationIdentity.createC("catalog", "pricing", "quote"))
      val (corpus, experiment) = _admitted_correlations()
      val assignment = OperationEvaluationAssignment(
        _success(OperationEvaluationName.parseC("variant-b")),
        Some(_success(OperationEvaluationText.parseC("execution-plan-b")))
      )
      val policy = _cross_sink_policy()
      val prepared0 = _success(ExecutionContext.prepareOperationEvaluation(
        _execution_context(clock.now(), policy),
        operation,
        Some(corpus),
        Some(experiment),
        Some(assignment)
      ))
      val sink = _success(OperationEvaluationSinkIdentity.createC(
        "corpus-evaluation-sink",
        "catalog",
        "textus-corpus"
      ))
      val prepared = _success(ExecutionContext.withActiveOperationEvaluationSink(prepared0, sink))
      val engine1 = create_manual_in_memory_job_engine(state, schedule, clock, timer1)
      val jobid = _success(engine1.submit(List(task), prepared))

      When("the first attempt requests a delayed retry and a new engine rehydrates it")
      engine1.drainOne() shouldBe true
      engine1.query(jobid).flatMap(_.retry.nextRetryDueAt) should not be empty
      engine1.shutdown()
      val timer2 = new InMemoryJobEngine.ManualJobTimer(clock)
      val engine2 = create_manual_in_memory_job_engine(state, schedule, clock, timer2)
      try {
        timer2.pendingCount shouldBe 1
        timer2.advanceBy(Duration.ofMillis(60L)) shouldBe 1
        engine2.drainAll()

        Then("both attempts correlate to one logical execution and Job but have distinct attempt and Task ids")
        engine2.query(jobid).map(_.status) shouldBe Some(JobStatus.Succeeded)
        val captured = correlations.synchronized(correlations.toVector)
        captured should have size 2
        captured.map(_.executionId).distinct should have size 1
        captured.map(_.attemptId).distinct should have size 2
        captured.flatMap(_.jobId).distinct shouldBe Vector(jobid)
        captured.flatMap(_.taskId).distinct should have size 2
        captured.map(_.operation).distinct shouldBe Vector(operation)
        captured.forall(_.parentExecutionId.isEmpty) shouldBe true
        captured.map(_.corpus).distinct shouldBe Vector(Some(corpus))
        captured.map(_.experiment).distinct shouldBe Vector(Some(experiment))
        activesinks.synchronized(activesinks.toVector) shouldBe Vector(Vector(sink), Vector(sink))
        assignments.synchronized(assignments.toVector) shouldBe Vector(
          Some(assignment),
          Some(assignment)
        )
        policies.synchronized(policies.toVector) shouldBe Vector(policy, policy)
      } finally {
        engine2.shutdown()
      }
    }

    "emit one automatic attempt pair before and after JobEngine rehydration" in {
      Given("a captured provider operation whose first Job attempt requests delayed retry")
      val state = InMemoryJobEngine.State()
      val schedule = InMemoryJobEngine.RetrySchedule(Vector(Duration.ofMillis(60L)))
      val clock = new ManualJobTimeSource(_instant)
      val timer1 = new InMemoryJobEngine.ManualJobTimer(clock)
      val attempts = new AtomicInteger(0)
      val subsystem = TestComponentFactory.emptySubsystem("evaluation-job-resume-capture")
      val sink = _success(DeterministicCorpusEvaluationSink.createC(
        "evaluation_job_resume",
        "test-corpus"
      ))
      val component = _capture_component(subsystem, sink)
      val operation = _success(OperationEvaluationOperationIdentity.createC(
        component.name,
        "operation",
        "retry"
      ))
      val prepared = _success(ExecutionContext.prepareOperationEvaluation(
        component.logic.executionContext(),
        operation
      ))
      val action = ResumeCaptureAction(
        Request.of(component = component.name, service = "operation", operation = "retry"),
        attempts
      )
      val rawtask = ActionTask(
        ActionId.generate(),
        action,
        ActionEngine.create(),
        Some(component)
      )
      val deliveryruntime = new OperationEvaluationDeliveryRuntime()
      val task = new OperationEvaluationActionTask(
        rawtask,
        new OperationEvaluationAttemptCapture(operation, deliveryruntime),
        (response, _) => Consequence.success(response)
      )
      val engine1 = create_manual_in_memory_job_engine(state, schedule, clock, timer1)
      val jobid = _success(engine1.submit(
        List(task),
        prepared,
        JobSubmitOption(persistence = JobPersistencePolicy.Persistent)
      ))

      When("the first attempt settles and a new JobEngine resumes the delayed retry")
      try {
        engine1.drainOne() shouldBe true
        engine1.query(jobid).flatMap(_.retry.nextRetryDueAt) should not be empty
        engine1.shutdown()
        val timer2 = new InMemoryJobEngine.ManualJobTimer(clock)
        val engine2 = create_manual_in_memory_job_engine(state, schedule, clock, timer2)
        timer2.pendingCount shouldBe 1
        timer2.advanceBy(Duration.ofMillis(60L)) shouldBe 1
        engine2.drainAll()

        Then("both attempts emit one distinct start-terminal pair under one logical Job execution")
        engine2.query(jobid).map(_.status) shouldBe Some(JobStatus.Succeeded)
        sink.facts.map(_.factKind.token) shouldBe Vector(
          "operation-start",
          "operation-terminal",
          "operation-start",
          "operation-terminal"
        )
        sink.facts.map(_.id).distinct should have size 4
        val correlations = sink.facts.map(_.correlation)
        correlations.map(_.executionId).distinct should have size 1
        correlations.map(_.attemptId).distinct should have size 2
        correlations.flatMap(_.jobId).distinct shouldBe Vector(jobid)
        correlations.flatMap(_.taskId).distinct should have size 2
        sink.facts.collect {
          case fact: OperationEvaluationTerminalFact => fact.outcome
        }.map(_.token) shouldBe Vector("failure", "success")
        sink.facts.collect {
          case fact: OperationEvaluationStartFact => fact.correlation.attemptId
          case fact: OperationEvaluationTerminalFact => fact.correlation.attemptId
        }.groupBy(identity).values.map(_.size).toVector should contain only 2
      } finally {
        deliveryruntime.close()
        subsystem.shutdown()
      }
    }
  }

  private final case class CorrelationTask(
    attempts: AtomicInteger,
    correlations: ArrayBuffer[OperationEvaluationCorrelation],
    activesinks: ArrayBuffer[Vector[OperationEvaluationSinkIdentity]],
    assignments: ArrayBuffer[Option[OperationEvaluationAssignment]],
    policies: ArrayBuffer[OperationEvaluationCrossSinkPolicy],
    actionid: ActionId = ActionId.generate()
  ) extends JobTask {
    def actionId: ActionId = actionid

    def run(ctx: ExecutionContext): TaskOutcome = {
      val attempted = _success(ExecutionContext.beginOperationEvaluationAttempt(ctx))
      val correlation = attempted.operationEvaluation.correlation.getOrElse(
        throw new IllegalStateException("operation evaluation attempt correlation missing")
      )
      correlations.synchronized {
        correlations += correlation
      }
      activesinks.synchronized {
        activesinks += attempted.operationEvaluation.activeSinks
      }
      assignments.synchronized {
        assignments += attempted.operationEvaluation.invocation.flatMap(_.assignment)
      }
      policies.synchronized {
        policies += attempted.cncfCore.scope.operationEvaluationCrossSinkPolicy
      }
      if (attempts.incrementAndGet() == 1)
        TaskFailed(Conclusion.simple("planned operation evaluation retry").copy(
          disposition = Disposition(Disposition.UserAction.RetryLater)
        ))
      else
        TaskSucceeded(OperationResponse.Scalar("ok"))
    }
  }

  private def _execution_context(
    instant: Instant,
    policy: OperationEvaluationCrossSinkPolicy
  ): ExecutionContext = {
    val clock = Clock.fixed(instant, ZoneOffset.UTC)
    val ids = IdGenerationContext.deterministic(
      IdGenerationContext.IdNamespace("operation_evaluation", "job"),
      clock,
      "retry-resume"
    )
    val context = ExecutionContext.withIdGenerationContext(ExecutionContext.create(clock), ids)
    context.withScope(ScopeContext.withOperationEvaluationCrossSinkPolicy(
      context.cncfCore.scope,
      policy
    ))
  }

  private def _cross_sink_policy(): OperationEvaluationCrossSinkPolicy = {
    val route = _success(OperationEvaluationCrossSinkRoute.createC(
      "experiment-evaluation-sink",
      "corpus-evaluation-sink"
    ))
    _success(OperationEvaluationCrossSinkPolicy.createC(Vector(route), 3))
  }

  private def _admitted_correlations(): (CorpusEvaluationCorrelation, ExperimentEvaluationCorrelation) = {
    val revision = _success(CorpusRevisionReference.parseC("revision-9"))
    val corpus = CorpusEvaluationCorrelation.create(
      revision,
      Some(_success(CorpusCaseReference.parseC("case-17")))
    )
    val experiment = _success(ExperimentEvaluationCorrelation.createC(
      _success(ExperimentReference.parseC("experiment-17")),
      Some(_success(ExperimentArmReference.parseC("arm-b"))),
      Some(_success(ExperimentRunReference.parseC("run-4"))),
      Some(revision)
    ))
    corpus -> experiment
  }

  private def _success[A](result: Consequence[A]): A =
    result.toOption.getOrElse(fail(result.toString))

  private def _capture_component(
    subsystem: org.goldenport.cncf.subsystem.Subsystem,
    sink: DeterministicCorpusEvaluationSink
  ): ResumeCaptureComponent = {
    val component = new ResumeCaptureComponent
    val componentid = ComponentId("org.goldenport.cncf.test.EvaluationJobResume")
    component.installSpi(sink)
    component.initialize(ComponentInit(
      subsystem,
      Component.Core.create(
        componentid.name,
        componentid,
        ComponentInstanceId.default(componentid),
        Protocol.empty
      ),
      ComponentOrigin.Main
    )).asInstanceOf[ResumeCaptureComponent]
    subsystem.add(component)
    component
  }
}

private final class ResumeCaptureComponent
    extends Component
    with CorpusEvaluationSinkSocket

private final case class ResumeCaptureAction(
  request: Request,
  attempts: AtomicInteger
) extends QueryAction {
  def createCall(core: ActionCall.Core): ActionCall =
    ResumeCaptureActionCall(core, attempts)
}

private final case class ResumeCaptureActionCall(
  core: ActionCall.Core,
  attempts: AtomicInteger
) extends ActionCall {
  def execute(): Consequence[OperationResponse] =
    if (attempts.incrementAndGet() == 1)
      Consequence.Failure(Conclusion.simple("planned captured retry").copy(
        disposition = Disposition(Disposition.UserAction.RetryLater)
      ))
    else
      Consequence.success(OperationResponse.Scalar("ok"))
}
