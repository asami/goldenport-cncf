package org.goldenport.cncf.job

import java.time.{Duration, Instant}
import scala.collection.mutable.ListBuffer
import org.goldenport.cncf.context.ExecutionContext
import org.goldenport.cncf.entity.{
  EntityRevisionRepresentation,
  EntityRevisionSpecSupport
}
import org.scalatest.{BeforeAndAfterEach, Suite}

/*
 * @since   May.  4, 2026
 * @version Jul. 25, 2026
 * @author  ASAMI, Tomoharu
 */
trait JobEngineTestFixture extends BeforeAndAfterEach { this: Suite =>
  protected val default_await_timeout_millis: Long = 3000L
  protected val default_await_poll_millis: Long = 10L

  private val _job_engines = ListBuffer.empty[JobEngine]

  protected final def register_job_engine[A <: JobEngine](engine: A): A =
    synchronized {
      _job_engines += engine
      engine
    }

  protected final def create_job_engine(
    schedulerConfig: InMemoryJobEngine.SchedulerConfig = InMemoryJobEngine.SchedulerConfig.default
  ): InMemoryJobEngine =
    register_job_engine(InMemoryJobEngine.create(schedulerConfig))

  protected final def create_job_entity_context(): ExecutionContext = {
    val context = ExecutionContext.test()
    EntityRevisionSpecSupport.registerRevisionBinding(
      context,
      JobEntityCollections.Job,
      JobEntity.entityPersistent,
      EntityRevisionRepresentation.Detached
    )
    context
  }

  protected final def create_in_memory_job_engine(
    runtimeState: InMemoryJobEngine.State = InMemoryJobEngine.State(),
    retrySchedule: InMemoryJobEngine.RetrySchedule = InMemoryJobEngine.RetrySchedule.default,
    schedulerConfig: InMemoryJobEngine.SchedulerConfig = InMemoryJobEngine.SchedulerConfig.default,
    timeSource: JobTimeSource = JobTimeSource.system,
    timer: Option[JobTimer] = None
  ): InMemoryJobEngine =
    register_job_engine(
      new InMemoryJobEngine(
        runtimeState = runtimeState,
        retrySchedule = retrySchedule,
        schedulerConfig = schedulerConfig,
        timeSource = timeSource,
        timer = timer
      )(scala.concurrent.ExecutionContext.global)
    )

  protected final def create_manual_job_engine(
    schedule: InMemoryJobEngine.RetrySchedule = InMemoryJobEngine.RetrySchedule(
      Vector(Duration.ofMillis(25L), Duration.ofMillis(50L), Duration.ofMillis(75L))
    ),
    state: InMemoryJobEngine.State = InMemoryJobEngine.State(),
    initialTime: Instant = Instant.parse("2026-05-04T00:00:00Z")
  ): JobEngineTestFixture.ManualFixture = {
    val fixture = JobEngineTestFixture.manual(schedule, state, initialTime)
    register_job_engine(fixture.engine)
    fixture
  }

  protected final def create_manual_in_memory_job_engine(
    state: InMemoryJobEngine.State,
    schedule: InMemoryJobEngine.RetrySchedule,
    clock: ManualJobTimeSource,
    timer: InMemoryJobEngine.ManualJobTimer
  ): InMemoryJobEngine =
    register_job_engine(JobEngineTestFixture.manualEngine(state, schedule, clock, timer))

  protected final def with_job_engine[A](
    schedulerConfig: InMemoryJobEngine.SchedulerConfig = InMemoryJobEngine.SchedulerConfig.default
  )(body: InMemoryJobEngine => A): A = {
    val engine = create_job_engine(schedulerConfig)
    body(engine)
  }

  protected final def await_condition(
    condition: => Boolean,
    timeoutMillis: Long = default_await_timeout_millis,
    pollMillis: Long = default_await_poll_millis
  ): Boolean = {
    val deadline = System.currentTimeMillis() + timeoutMillis
    var matched = condition
    while (!matched && System.currentTimeMillis() < deadline) {
      Thread.sleep(pollMillis)
      matched = condition
    }
    matched
  }

  protected final def await_result(
    engine: JobEngine,
    jobId: JobId,
    timeoutMillis: Long = default_await_timeout_millis,
    pollMillis: Long = default_await_poll_millis
  ): Option[JobResult] = {
    val deadline = System.currentTimeMillis() + timeoutMillis
    var result = Option.empty[JobResult]
    while (result.isEmpty && System.currentTimeMillis() < deadline) {
      result = engine.getResult(jobId)
      if (result.isEmpty)
        Thread.sleep(pollMillis)
    }
    result
  }

  protected final def await_query(
    engine: JobEngine,
    jobId: JobId,
    statuses: Set[JobStatus] = Set.empty,
    timeoutMillis: Long = default_await_timeout_millis,
    pollMillis: Long = default_await_poll_millis
  ): Option[JobQueryReadModel] = {
    val deadline = System.currentTimeMillis() + timeoutMillis
    var result = Option.empty[JobQueryReadModel]
    def ready: Boolean =
      result.exists(x => statuses.isEmpty || statuses.contains(x.status))
    while (!ready && System.currentTimeMillis() < deadline) {
      result = engine.query(jobId)
      if (!ready)
        Thread.sleep(pollMillis)
    }
    result.filter(x => statuses.isEmpty || statuses.contains(x.status))
  }

  protected final def await_status(
    engine: JobEngine,
    jobId: JobId,
    statuses: Set[JobStatus],
    timeoutMillis: Long = default_await_timeout_millis,
    pollMillis: Long = default_await_poll_millis
  ): Option[JobStatus] = {
    val deadline = System.currentTimeMillis() + timeoutMillis
    var result = Option.empty[JobStatus]
    def ready: Boolean =
      result.exists(statuses.contains)
    while (!ready && System.currentTimeMillis() < deadline) {
      result = engine.getStatus(jobId)
      if (!ready)
        Thread.sleep(pollMillis)
    }
    result.filter(statuses.contains)
  }

  protected final def shutdown_registered_job_engines(): Unit = {
    val engines =
      synchronized {
        val xs = _job_engines.toVector
        _job_engines.clear()
        xs
      }
    engines.reverse.foreach(_.shutdown())
  }

  abstract override protected final def afterEach(): Unit =
    try {
      shutdown_registered_job_engines()
    } finally {
      super.afterEach()
    }
}

object JobEngineTestFixture {
  final case class ManualFixture(
    engine: InMemoryJobEngine,
    clock: ManualJobTimeSource,
    timer: InMemoryJobEngine.ManualJobTimer
  )

  def manual(
    schedule: InMemoryJobEngine.RetrySchedule = InMemoryJobEngine.RetrySchedule(
      Vector(Duration.ofMillis(25L), Duration.ofMillis(50L), Duration.ofMillis(75L))
    ),
    state: InMemoryJobEngine.State = InMemoryJobEngine.State(),
    initialTime: Instant = Instant.parse("2026-05-04T00:00:00Z")
  ): ManualFixture = {
    val clock = new ManualJobTimeSource(initialTime)
    val timer = new InMemoryJobEngine.ManualJobTimer(clock)
    ManualFixture(
      new InMemoryJobEngine(
        runtimeState = state,
        retrySchedule = schedule,
        schedulerConfig = InMemoryJobEngine.SchedulerConfig(workerCount = 1, autoStartWorkers = false),
        timeSource = clock,
        timer = Some(timer)
      )(scala.concurrent.ExecutionContext.global),
      clock,
      timer
    )
  }

  def manualEngine(
    state: InMemoryJobEngine.State,
    schedule: InMemoryJobEngine.RetrySchedule,
    clock: ManualJobTimeSource,
    timer: InMemoryJobEngine.ManualJobTimer
  ): InMemoryJobEngine =
    new InMemoryJobEngine(
      runtimeState = state,
      retrySchedule = schedule,
      schedulerConfig = InMemoryJobEngine.SchedulerConfig(workerCount = 1, autoStartWorkers = false),
      timeSource = clock,
      timer = Some(timer)
    )(scala.concurrent.ExecutionContext.global)
}
