package org.goldenport.cncf.processexecution

import java.io.{ByteArrayInputStream, ByteArrayOutputStream, IOException}
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.{ConcurrentLinkedQueue, CountDownLatch, FutureTask, TimeUnit}
import java.util.concurrent.atomic.{AtomicInteger, AtomicReference}
import scala.jdk.CollectionConverters.*
import org.goldenport.cncf.workspace.{WorkspaceBinding, WorkspaceId}
import org.goldenport.cncf.config.RuntimeConfig
import org.goldenport.cncf.context.{ExecutionContext, GlobalContext, ScopeContext, ScopeKind}
import org.goldenport.cncf.unitofwork.{UnitOfWork, UnitOfWorkInterpreter, UnitOfWorkOp}
import org.goldenport.cncf.resource.{ResourceTreeAccess, ResourceTreeEntry, ResourceTreeLimits, ResourceTreeReference}
import org.goldenport.cncf.subsystem.SystemNode
import org.goldenport.cncf.workarea.WorkAreaSpace
import org.scalacheck.{Gen, Prop, Test}
import org.scalatest.GivenWhenThen
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

/*
 * Executable specification for Phase 34 controlled local Process Execution.
 *
 * @since   Jul. 17, 2026
 *  version Jul. 30, 2026
 *  version Oct. 24, 2026
 * @version Dec. 21, 2026
 * @author  ASAMI, Tomoharu
 */
final class LocalProcessExecutionDriverSpec extends AnyWordSpec with Matchers with GivenWhenThen {
  private val _exit_codes = Gen.choose(1, 15)
  private val _flooding_streams = Gen.oneOf(
    "flood-stdout" -> ProcessExecutionStream.Stdout,
    "flood-stderr" -> ProcessExecutionStream.Stderr
  )
  private val _java_path =
    java.nio.file.Paths.get(System.getProperty("java.home"), "bin", "java").toString
  private val _probe_classpath =
    java.nio.file.Paths.get(
      classOf[LocalProcessExecutionDriverSpec].getProtectionDomain.getCodeSource.getLocation.toURI
    ).toString
  private val _fixed_arguments = Vector(
    "-cp",
    _probe_classpath,
    "org.goldenport.cncf.processexecution.ProcessExecutionLocalDriverProbe"
  )

  "Local Process Execution driver" should {
    "leave terminal acknowledgement to the durable caller without changing the native result or legacy events" in {
      Given("a real harmless SBT-tagged process whose driver reports progress")
      val root = _sbt_root()
      val cleanup = new ProcessExecutionWorkArea(root)
      val area = new ProcessExecutionWorkArea(Files.createDirectory(root.resolve("workarea")))
      val events = new ConcurrentLinkedQueue[ProcessExecutionProgressEvent]()
      val observer = new ProcessExecutionProgress {
        def report(event: ProcessExecutionProgressEvent): Unit = { events.add(event); () }
      }
      val driver = new LocalProcessExecutionDriver(progress = observer)
      val execution = _sbt_execution(root, SbtOperation.Compile)
      try {
        When("the opted-in path awaits the completed child")
        val durable = driver.startDurableC(execution, area).flatMap(_.awaitC).toOption.get
        Then("launch and wait events are visible and the native exit is not advertised as a sealed result")
        durable.termination shouldBe ProcessExecutionTermination.Exited(0)
        events.iterator().asScala.map(_.state).toVector shouldBe Vector(
          ProcessExecutionProgressState.Launching, ProcessExecutionProgressState.Started, ProcessExecutionProgressState.Waiting)
        driver.observeDurableSeal(execution, durable)
        events.iterator().asScala.toVector.last.state shouldBe ProcessExecutionProgressState.Terminal
        events.clear()
        When("the same driver receives an ordinary SBT operation")
        val ordinary = driver.startC(execution, area).flatMap(_.awaitC).toOption.get
        Then("the same exit is accompanied by the unchanged legacy terminal event")
        ordinary.termination shouldBe durable.termination
        events.iterator().asScala.toVector.last.state shouldBe ProcessExecutionProgressState.Terminal
      } finally { driver.close(); area.close(); cleanup.close() }
    }

    "automatically cancel a generic UnitOfWork process through the runtime driver stop entry" in {
      Given("an ordinary UnitOfWork process and its runtime-owned local driver without an application cancellation callback")
      val driver = new LocalProcessExecutionDriver()
      GlobalContext.set(GlobalContext(WorkAreaSpace.create(RuntimeConfig.default)))
      val base = ExecutionContext.create()
      val scope = ScopeContext(kind = ScopeKind.Runtime, name = "runtime-stop-spec", parent = None,
        observabilitycontext = base.observability, processexecutiondriveroption = Some(driver))
      val uow = new UnitOfWork(base.withScope(scope))
      val execution = _execution(Vector("10"), _limits(executiontimeout = 20000L),
        executable = "/bin/sleep", fixedarguments = Vector.empty)
      val result = new AtomicReference[org.goldenport.Consequence[ProcessExecutionResult]]()
      val worker = new Thread(() => {
        result.set(new UnitOfWorkInterpreter(uow).interpret(UnitOfWorkOp.ProcessExec(execution)))
      })
      worker.setDaemon(true)
      try {
        When("the runtime stop entry is called while the actual interpreter owns an active process handle")
        worker.start()
        _await_condition(driver.activeHandleCount == 1, 5000L)
        val stopped = driver.requestStopC()
        worker.join(5000L)
        Then("the ordinary UnitOfWork returns its actual cancelled receipt and completes normal resource finalization")
        stopped.isSuccess shouldBe true
        worker.isAlive shouldBe false
        Option(result.get).flatMap(_.toOption).map(_.termination) shouldBe Some(ProcessExecutionTermination.Cancelled)
        driver.activeProcessCount shouldBe 0
        driver.activeHandleCount shouldBe 0
        driver.terminationConfirmed shouldBe true
      } finally {
        driver.close()
        worker.join(5000L)
        uow.dispose()
      }
    }

    "retain captures and the owning await when a runtime stop closes admission" in {
      Given("an admitted SBT handle whose real local process writes both streams before waiting")
      val root = _sbt_root()
      val cleanup = new ProcessExecutionWorkArea(root)
      val ready = root.resolve("ready")
      val script = Files.writeString(root.resolve("waiting.sh"), """trap 'exit 0' TERM
printf 'retained-output'
printf 'retained-error' >&2
printf ready > "$1"
while :; do /bin/sleep 1; done
""")
      val launcher = new LocalProcessLauncher {
        def startBlocking(command: Vector[String]): Process = throw new IOException("explicit cwd required")
        override def startBlocking(command: Vector[String], workingDirectory: Path, environment: Map[String, String]): Process =
          LocalProcessLauncher.local.startBlocking(Vector("/bin/sh", script.toString, ready.toString), workingDirectory, environment)
      }
      val driver = new LocalProcessExecutionDriver("stopping-build", launcher)
      val execution = _sbt_execution(root, SbtOperation.Test, limits = _limits(executiontimeout = 10000L))
      try {
        When("the runtime requests stop after output is written and before the owning handle is awaited")
        val handle = driver.startC(execution).toOption.get
        _await_condition(Files.exists(ready), 3000L)
        val stopped = driver.requestStopC()
        val retained = driver.activeHandleCount
        val refused = driver.startC(execution).flatMap(_.awaitC)
        val result = handle.awaitC.toOption.get
        val repeated = handle.awaitC.toOption.get
        Then("admission is closed while the original await preserves cancellation, captures and normal cleanup")
        stopped.isSuccess shouldBe true
        retained shouldBe 1
        refused.toOption.map(_.termination) shouldBe Some(ProcessExecutionTermination.NotStarted)
        result.termination shouldBe ProcessExecutionTermination.Cancelled
        _text(result.stdout) shouldBe "retained-output"
        _text(result.stderr) shouldBe "retained-error"
        repeated shouldBe result
        driver.activeProcessCount shouldBe 0
        driver.activeHandleCount shouldBe 0
        driver.terminationConfirmed shouldBe true
      } finally { driver.close(); cleanup.close() }
    }

    "force a retained TERM-resistant grandchild after its root exits before the grace expires" in {
      Given("a real owned root, child and TERM-resistant grandchild with explicit fixture PID files")
      val root = _sbt_root()
      val cleanup = new ProcessExecutionWorkArea(root)
      val grandpid = root.resolve("grandchild.pid")
      val childpid = root.resolve("child.pid")
      val grand = Files.writeString(root.resolve("grandchild.sh"), """trap '' TERM
printf 'grandchild-output'
printf '%s' "$$" > "$1"
while :; do :; done
""")
      val child = Files.writeString(root.resolve("child.sh"), """trap 'exit 0' TERM
/bin/sh "$1" "$2" &
printf '%s' "$$" > "$3"
wait
""")
      val script = Files.writeString(root.resolve("root.sh"), """trap 'exit 0' TERM
/bin/sh "$1" "$2" "$3" "$4" &
printf 'root-output'
printf 'root-error' >&2
wait
""")
      val process = new AtomicReference[Process]()
      val launcher = new LocalProcessLauncher {
        def startBlocking(command: Vector[String]): Process = throw new IOException("explicit cwd required")
        override def startBlocking(command: Vector[String], workingDirectory: Path, environment: Map[String, String]): Process = {
          val actual = LocalProcessLauncher.local.startBlocking(Vector("/bin/sh", script.toString,
            child.toString, grand.toString, grandpid.toString, childpid.toString), workingDirectory, environment)
          process.set(actual)
          actual
        }
      }
      val driver = new LocalProcessExecutionDriver("tree-stop", launcher)
      var owned = Vector.empty[ProcessHandle]
      try {
        When("stop snapshots the tree, the root exits on TERM and the resistant descendant outlives the root")
        val handle = driver.startC(_sbt_execution(root, SbtOperation.Test,
          limits = _limits(executiontimeout = 10000L, terminationgrace = 1000L))).toOption.get
        _await_condition(Files.exists(grandpid) && Files.size(grandpid) > 0L && Files.exists(childpid) && Files.size(childpid) > 0L, 3000L)
        val grandhandle = ProcessHandle.of(Files.readString(grandpid).toLong).get()
        owned = Vector(ProcessHandle.of(Files.readString(childpid).toLong).get(), grandhandle)
        val awaited = new FutureTask[org.goldenport.Consequence[ProcessExecutionResult]](() => handle.awaitC)
        val awaiting = new Thread(awaited)
        awaiting.setDaemon(true)
        awaiting.start()
        val stopper = new Thread(() => { driver.requestStopC(); () })
        stopper.setDaemon(true)
        stopper.start()
        _await_condition(!process.get.isAlive, 1500L)
        val rootfirst = grandhandle.isAlive
        val premature = awaited.isDone
        stopper.join(4000L)
        val result = awaited.get(3000L, TimeUnit.MILLISECONDS).toOption.get
        Then("the same cancellation waits for retained descendants, forces the survivor and retains actual streams")
        rootfirst shouldBe true
        premature shouldBe false
        stopper.isAlive shouldBe false
        process.get.isAlive shouldBe false
        owned.foreach(_.isAlive shouldBe false)
        result.termination shouldBe ProcessExecutionTermination.Cancelled
        _text(result.stdout) should include ("root-output")
        _text(result.stdout) should include ("grandchild-output")
        _text(result.stderr) should include ("root-error")
        driver.activeHandleCount shouldBe 0
      } finally {
        driver.close()
        owned.foreach(handle => if (handle.isAlive) handle.destroyForcibly())
        Option(process.get).foreach(value => if (value.isAlive) value.destroyForcibly())
        cleanup.close()
      }
    }

    Vector(true, false).foreach { initiallyalive =>
    s"retain an incomplete observation when descendant inspection is unavailable and root initially alive is $initiallyalive" in {
      Given("a controlled process with unavailable descendant inspection or a root that already exited before any tree observation")
      val root = _sbt_root()
      val cleanup = new ProcessExecutionWorkArea(root)
      val events = new ConcurrentLinkedQueue[ProcessExecutionProgressEvent]()
      val destroyed = new AtomicInteger(0)
      val observer = new ProcessExecutionProgress {
        def report(event: ProcessExecutionProgressEvent): Unit = { events.add(event); () }
      }
      val launcher = new LocalProcessLauncher {
        def startBlocking(command: Vector[String]): Process = throw new IOException("explicit cwd required")
        override def startBlocking(command: Vector[String], workingDirectory: Path, environment: Map[String, String]): Process = new Process {
          private val _alive = new java.util.concurrent.atomic.AtomicBoolean(initiallyalive)
          def getInputStream = new ByteArrayInputStream("kept-output".getBytes(StandardCharsets.UTF_8))
          def getErrorStream = new ByteArrayInputStream("kept-error".getBytes(StandardCharsets.UTF_8))
          def getOutputStream = new ByteArrayOutputStream()
          def waitFor(): Int = 0
          def exitValue(): Int = if (_alive.get) throw new IllegalThreadStateException() else 0
          def destroy(): Unit = { destroyed.incrementAndGet(); _alive.set(false) }
          override def isAlive(): Boolean = _alive.get
        }
      }
      val driver = new LocalProcessExecutionDriver("unconfirmed-stop", launcher, observer)
      val execution = _sbt_execution(root, SbtOperation.Test)
      try {
        When("runtime stop observes the root exit but cannot confirm the process tree before awaiting")
        val handle = driver.startC(execution).toOption.get
        val another = driver.startC(execution).toOption.get
        val stopped = driver.requestStopC()
        val result = handle.awaitC.toOption.get
        val second = another.awaitC.toOption.get
        val last = events.iterator().asScala.toVector.last
        Then("the result retains captures and Incomplete while telemetry cannot claim a terminal exit")
        stopped.isFaillure shouldBe true
        second.termination shouldBe ProcessExecutionTermination.TerminationUnconfirmed
        destroyed.get shouldBe (if (initiallyalive) 2 else 0)
        result.termination shouldBe ProcessExecutionTermination.TerminationUnconfirmed
        SbtExecutionResult(SbtTarget(execution.definition._sbt_metadata.get.binding.workspaceId), SbtOperation.Test, result).outcome shouldBe
          SbtExecutionOutcome.Incomplete(ProcessExecutionTermination.TerminationUnconfirmed)
        _text(result.stdout) shouldBe "kept-output"
        _text(result.stderr) shouldBe "kept-error"
        last.state shouldBe ProcessExecutionProgressState.Uncertain
        last.termination shouldBe None
        last.exitCode shouldBe None
        driver.terminationConfirmed shouldBe false
        intercept[IllegalStateException](driver.close()).getMessage shouldBe
          "Local Process Execution termination could not be confirmed"
        driver.terminationConfirmed shouldBe false
      } finally { intercept[IllegalStateException](driver.close()); cleanup.close() }
    }
    }

    "fail ordinary owned shutdown while closing every resource when process termination is unconfirmed" in {
      Given("a SystemNode owning an ordinary marker before a local driver with two unconfirmed process trees")
      val node = SystemNode.create()
      val closed = new AtomicInteger(0)
      val destroyed = new AtomicInteger(0)
      val launcher = new LocalProcessLauncher {
        def startBlocking(command: Vector[String]): Process = new Process {
          private val _alive = new java.util.concurrent.atomic.AtomicBoolean(true)
          def getInputStream = new ByteArrayInputStream(Array.emptyByteArray)
          def getErrorStream = new ByteArrayInputStream(Array.emptyByteArray)
          def getOutputStream = new ByteArrayOutputStream()
          def waitFor(): Int = 0
          def exitValue(): Int = if (_alive.get) throw new IllegalThreadStateException() else 0
          def destroy(): Unit = { destroyed.incrementAndGet(); _alive.set(false) }
          override def isAlive(): Boolean = _alive.get
        }
      }
      val driver = new LocalProcessExecutionDriver("ordinary-unconfirmed-close", launcher)
      node.ownRuntimeResourceC(new AutoCloseable {
        def close(): Unit = { closed.incrementAndGet(); () }
      }).isSuccess shouldBe true
      node.ownRuntimeResourceC(driver).isSuccess shouldBe true
      try {
        driver.startC(_execution(Vector("streams", "literal"))).isSuccess shouldBe true
        driver.startC(_execution(Vector("streams", "literal"))).isSuccess shouldBe true
        driver.activeHandleCount shouldBe 2
        When("ordinary SystemNode shutdown closes its last-registered driver before the other owned resource")
        val result = node.shutdownC()
        val repeated = node.shutdownC()
        Then("both handles receive cleanup, the remaining resource closes and the shutdown retains failed confirmation")
        result.isFaillure shouldBe true
        repeated.isFaillure shouldBe true
        destroyed.get shouldBe 2
        closed.get shouldBe 1
        node.state shouldBe SystemNode.State.Stopped
        driver.activeHandleCount shouldBe 0
        driver.activeProcessCount shouldBe 0
        driver.terminationConfirmed shouldBe false
        intercept[IllegalStateException](driver.close()).getMessage shouldBe
          "Local Process Execution termination could not be confirmed"
      } finally { node.shutdownC() }
    }

    "observe sequential admitted SBT exits without changing results or disclosing command data" in {
      Given("one runtime driver, admitted Compile, Test and FixCheck operations with differing budgets, and a metadata observer")
      val root = _sbt_root()
      val cleanup = new ProcessExecutionWorkArea(root)
      val events = new ConcurrentLinkedQueue[ProcessExecutionProgressEvent]()
      val observer = new ProcessExecutionProgress {
        def report(event: ProcessExecutionProgressEvent): Unit = { events.add(event); () }
      }
      val driver = new LocalProcessExecutionDriver(progress = observer)
      val executions = Vector(
        _sbt_execution(root, SbtOperation.Compile, executable = Paths.get("/usr/bin/true"),
          limits = _limits(launchtimeout = 3100L, executiontimeout = 7200L, terminationgrace = 120L)),
        _sbt_execution(root, SbtOperation.Test, executable = Paths.get("/usr/bin/false"),
          limits = _limits(launchtimeout = 4300L, executiontimeout = 9100L, terminationgrace = 240L)),
        _sbt_execution(root, SbtOperation.FixCheck, executable = Paths.get("/usr/bin/true")),
        _sbt_execution(root, SbtOperation.FixCheck, executable = Paths.get("/usr/bin/false")))
      try {
        When("the local driver starts and awaits all real processes consecutively, including repeated awaits")
        val results = executions.map { execution =>
          val handle = driver.startC(execution).toOption.get
          handle.awaitC.toOption.get -> handle.awaitC.toOption.get
        }
        val observed = events.iterator().asScala.toVector
        val lines = observed.map(ProcessExecutionProgress.jsonLine)
        Then("each operation reports launch, observed start, wait and actual exit once with unchanged zero and nonzero results")
        results.foreach { case (first, repeated) => repeated shouldBe first }
        results.map(_._1.termination) shouldBe Vector(ProcessExecutionTermination.Exited(0), ProcessExecutionTermination.Exited(1),
          ProcessExecutionTermination.Exited(0), ProcessExecutionTermination.Exited(1))
        val checks = executions.drop(2).zip(results.drop(2)).map { case (execution, (result, _)) =>
          SbtExecutionAdmission.decode(SbtTarget(execution.definition._sbt_metadata.get.binding.workspaceId),
            SbtOperation.FixCheck, execution, result)
        }
        checks.map(_.outcome) shouldBe Vector(SbtExecutionOutcome.Succeeded, SbtExecutionOutcome.Failed(1))
        checks.map(_.processResult) shouldBe results.drop(2).map(_._1)
        checks.foreach(_.testSelection shouldBe None)
        observed.grouped(4).zip(executions.zip(results)).foreach { case (group, (execution, (result, _))) =>
          group.map(_.state) shouldBe Vector(ProcessExecutionProgressState.Launching,
            ProcessExecutionProgressState.Started, ProcessExecutionProgressState.Waiting, ProcessExecutionProgressState.Terminal)
          group.map(_.operation).distinct shouldBe Vector(execution.definition._sbt_metadata.get.operation)
          group.map(_.workspaceId.print).distinct shouldBe Vector("project")
          group.map(_.programIdentity).distinct shouldBe Vector("project-build")
          group.head.pid shouldBe None
          group.head.launchTimeoutMillis shouldBe execution.effectiveLimits.launchTimeoutMillis
          group.head.executionTimeoutMillis shouldBe execution.effectiveLimits.executionTimeoutMillis
          group.head.terminationGraceMillis shouldBe execution.effectiveLimits.terminationGraceMillis
          val launching = io.circe.parser.parse(ProcessExecutionProgress.jsonLine(group.head)
            .stripPrefix("[cncf-sbt-event] ")).toOption.get
          launching.hcursor.get[String]("operation").toOption shouldBe Some(execution.definition._sbt_metadata.get.operation match {
            case SbtOperation.Compile => "compile"
            case SbtOperation.Test => "test"
            case SbtOperation.TestOnly => "test-only"
            case SbtOperation.FixCheck => "fix-check"
          })
          launching.hcursor.get[Long]("launchTimeoutMillis").toOption shouldBe execution.effectiveLimits.launchTimeoutMillis
          launching.hcursor.get[Long]("executionTimeoutMillis").toOption shouldBe execution.effectiveLimits.executionTimeoutMillis
          launching.hcursor.get[Long]("terminationGraceMillis").toOption shouldBe execution.effectiveLimits.terminationGraceMillis
          group.tail.foreach { event =>
            event.launchTimeoutMillis shouldBe None
            event.executionTimeoutMillis shouldBe None
            event.terminationGraceMillis shouldBe None
            val json = io.circe.parser.parse(ProcessExecutionProgress.jsonLine(event)
              .stripPrefix("[cncf-sbt-event] ")).toOption.get
            json.asObject.get.keys.toSet.intersect(Set("launchTimeoutMillis", "executionTimeoutMillis", "terminationGraceMillis")) shouldBe empty
          }
          group.tail.flatMap(_.pid).distinct should have size 1
          group.last.exitCode shouldBe (result.termination match {
            case ProcessExecutionTermination.Exited(code) => Some(code)
            case _ => None
          })
          group.last.termination shouldBe Some(result.termination)
          group.dropRight(1).foreach(_.termination shouldBe None)
        }
        observed should have size 16
        lines.foreach { line =>
          line should startWith ("[cncf-sbt-event] {")
          line should not include "TEXTUS_BUILD_PROFILE"
          line should not include "controlled"
          line should not include "--batch"
          line should not include root.toString
          line should not include "stdout"
          line should not include "stderr"
        }
        driver.activeProcessCount shouldBe 0
        driver.activeHandleCount shouldBe 0
      } finally { driver.close(); cleanup.close() }
    }

    "isolate observer failures from actual SBT launch and completion" in {
      Given("an admitted real local SBT-tagged process and an observer throwing at every event")
      val root = _sbt_root()
      val cleanup = new ProcessExecutionWorkArea(root)
      val count = new AtomicInteger(0)
      val observer = new ProcessExecutionProgress {
        def report(event: ProcessExecutionProgressEvent): Unit = {
          count.incrementAndGet()
          throw new IllegalStateException("observer failure")
        }
      }
      val driver = new LocalProcessExecutionDriver(progress = observer)
      try {
        When("the driver launches and awaits the admitted process")
        val result = driver.startC(_sbt_execution(root, SbtOperation.Compile)).flatMap(_.awaitC)
        Then("the unchanged actual result and cleanup survive all four observer failures")
        result.toOption.map(_.termination) shouldBe Some(ProcessExecutionTermination.Exited(0))
        count.get shouldBe 4
        driver.activeProcessCount shouldBe 0
        driver.activeHandleCount shouldBe 0
      } finally { driver.close(); cleanup.close() }
    }

    Vector("removed", "non-executable").foreach { condition =>
      s"confirm a $condition admitted SBT executable was not started and permit only fresh dispatch after restoration" in {
        Given(s"an admitted owned executable later made $condition and a controlled successful launcher")
        val root = _sbt_root()
        val cleanup = new ProcessExecutionWorkArea(root)
        val executable = _sbt_executable(root)
        val execution = _sbt_execution(root, SbtOperation.Test, executable = executable)
        val workarea = new ProcessExecutionWorkArea(Files.createDirectory(root.resolve("workarea")))
        val calls = new ConcurrentLinkedQueue[(Vector[String], Path, Map[String, String])]()
        val events = new ConcurrentLinkedQueue[ProcessExecutionProgressEvent]()
        val observer = new ProcessExecutionProgress {
          def report(event: ProcessExecutionProgressEvent): Unit = { events.add(event); () }
        }
        val driver = new LocalProcessExecutionDriver("unavailable-build", _sbt_launcher(calls, succeed = true), observer)
        if (condition == "removed") Files.delete(executable)
        else Files.setPosixFilePermissions(executable, PosixFilePermissions.fromString("rw-------"))
        try {
          When("both start variants receive the execution before any launcher submission")
          val handles = Vector(driver.startC(execution), driver.startC(execution, workarea)).map(_.toOption.get)
          val results = handles.map(_.awaitC.toOption.get)

          Then("both completed handles retain empty actual results without launcher calls or active resources")
          results.foreach { result =>
            result.termination shouldBe ProcessExecutionTermination.NotStarted
            result.stdout shouldBe ProcessExecutionCapture(Vector.empty, 0L, truncated = false)
            result.stderr shouldBe ProcessExecutionCapture(Vector.empty, 0L, truncated = false)
            result.artifacts shouldBe empty
            result.elapsedMillis should be >= 0L
            result.elapsedMillis should be < 5000L
            result.safeProgramIdentity shouldBe execution.definition.safeProgramIdentity
          }
          val prelaunch = events.iterator().asScala.toVector
          prelaunch should have size 2
          prelaunch.foreach { event =>
            event.state shouldBe ProcessExecutionProgressState.Terminal
            event.termination shouldBe Some(ProcessExecutionTermination.NotStarted)
            event.pid shouldBe None
            event.exitCode shouldBe None
          }
          calls shouldBe empty
          driver.activeProcessCount shouldBe 0
          driver.activeHandleCount shouldBe 0

          When("the same owned executable is restored and fresh starts are explicitly requested")
          if (condition == "removed") Files.createFile(executable)
          Files.setPosixFilePermissions(executable, PosixFilePermissions.fromString("rwx------"))
          val fresh = Vector(driver.startC(execution), driver.startC(execution, workarea)).map(_.flatMap(_.awaitC))
          handles.foreach(_.cancelC)
          val retained = handles.map(_.awaitC.toOption.get)

          Then("only the fresh calls dispatch normally and the first handles remain permanently completed")
          fresh.foreach(_.toOption.map(_.termination) shouldBe Some(ProcessExecutionTermination.Exited(0)))
          retained shouldBe results
          calls should have size 2
          calls.iterator().asScala.toVector.foreach { case (command, cwd, environment) =>
            command.head shouldBe executable.toRealPath().toString
            command.last shouldBe "test"
            cwd shouldBe root.resolve("checkout").toRealPath()
            environment shouldBe Map("TEXTUS_BUILD_PROFILE" -> "controlled")
          }
          driver.activeProcessCount shouldBe 0
          driver.activeHandleCount shouldBe 0
        } finally { driver.close(); workarea.close(); cleanup.close() }
      }
    }

    "confirm closed-before-start typed SBT without changing generic or Git closure failures" in {
      Given("a closed driver and admitted SBT, generic and Git executions")
      val root = _sbt_root()
      val cleanup = new ProcessExecutionWorkArea(root)
      val workarea = new ProcessExecutionWorkArea(Files.createDirectory(root.resolve("workarea")))
      val execution = _sbt_execution(root, SbtOperation.Compile)
      val gitfixture = GitExecutionSpecSupport.create()
      val gitexecution = GitExecutionAdmission.resolveC(gitfixture.context, gitfixture.target, GitOperation.Head).toOption.get
      val generic = _execution(Vector("streams", "literal"))
      val calls = new ConcurrentLinkedQueue[(Vector[String], Path, Map[String, String])]()
      val driver = new LocalProcessExecutionDriver("closed-build", _sbt_launcher(calls))
      driver.close()
      try {
        When("each execution is submitted through both start variants after closure")
        val typed = Vector(driver.startC(execution), driver.startC(execution, workarea)).map(_.flatMap(_.awaitC))
        val other = Vector(generic, gitexecution).flatMap(value =>
          Vector(driver.startC(value), driver.startC(value, workarea)))

        Then("only typed SBT has confirmed NotStarted results and no call allocates active work")
        typed.foreach(_.toOption.map(_.termination) shouldBe Some(ProcessExecutionTermination.NotStarted))
        other.foreach(_.isFaillure shouldBe true)
        calls shouldBe empty
        driver.activeProcessCount shouldBe 0
        driver.activeHandleCount shouldBe 0
      } finally { driver.close(); workarea.close(); cleanup.close(); gitfixture.close() }
    }

    "reject malformed tagged requests before classifying unavailable executables or closed drivers" in {
      Given("an admitted SBT execution with a forged argv and its owned executable removed after admission")
      val root = _sbt_root()
      val cleanup = new ProcessExecutionWorkArea(root)
      val executable = _sbt_executable(root)
      val admitted = _sbt_execution(root, SbtOperation.Test, executable = executable)
      val execution = admitted.copy(request = admitted.request.copy(arguments = Vector("unapproved")))
      val workarea = new ProcessExecutionWorkArea(Files.createDirectory(root.resolve("workarea")))
      val calls = new ConcurrentLinkedQueue[(Vector[String], Path, Map[String, String])]()
      val driver = new LocalProcessExecutionDriver("malformed-build", _sbt_launcher(calls))
      Files.delete(executable)
      try {
        When("both variants receive the malformed request before and after driver closure")
        val open = Vector(driver.startC(execution), driver.startC(execution, workarea))
        driver.close()
        val closed = Vector(driver.startC(execution), driver.startC(execution, workarea))

        Then("request validation fails structurally instead of producing a NotStarted receipt")
        (open ++ closed).foreach(_.isFaillure shouldBe true)
        calls shouldBe empty
        driver.activeProcessCount shouldBe 0
        driver.activeHandleCount shouldBe 0
      } finally { driver.close(); workarea.close(); cleanup.close() }
    }

    "retain an honest final audit when a timed-out launcher continues beyond an empty stop snapshot" in {
      Given("an admitted execution and an actual launcher Callable held past its deadline despite interruption")
      val root = _sbt_root()
      val cleanup = new ProcessExecutionWorkArea(root)
      val release = new java.util.concurrent.CountDownLatch(1)
      val entered = new java.util.concurrent.CountDownLatch(1)
      val returned = new java.util.concurrent.CountDownLatch(1)
      val process = new AtomicReference[Process]()
      val launcher = new LocalProcessLauncher {
        def startBlocking(command: Vector[String]): Process = throw new IOException("explicit cwd required")
        override def startBlocking(command: Vector[String], workingDirectory: Path, environment: Map[String, String]): Process = {
          entered.countDown()
          while (release.getCount > 0L) {
            try release.await()
            catch { case _: InterruptedException => () }
          }
          try {
            val actual = LocalProcessLauncher.local.startBlocking(Vector("/usr/bin/true"), workingDirectory, environment)
            process.set(actual)
            actual
          } finally returned.countDown()
        }
      }
      val driver = new LocalProcessExecutionDriver("late-launch", launcher)
      try {
        When("launch times out, stop snapshots no registered handle and normal close clears only owned registries")
        val result = driver.startC(_sbt_execution(root, SbtOperation.Test, limits = _limits(launchtimeout = 100L))).flatMap(_.awaitC)
        val stopped = driver.requestStopC()
        val before = driver.terminationConfirmed
        intercept[IllegalStateException](driver.close())
        val after = driver.terminationConfirmed
        release.countDown()
        val finished = returned.await(5000L, TimeUnit.MILLISECONDS)
        _await_condition(Option(process.get).forall(value => !value.isAlive), 5000L)
        Then("successful empty stop does not certify in-flight or abandoned launch cleanup, even after close")
        entered.getCount shouldBe 0L
        result.toOption.map(_.termination) shouldBe Some(ProcessExecutionTermination.LaunchFailed)
        stopped.isSuccess shouldBe true
        before shouldBe false
        after shouldBe false
        finished shouldBe true
        driver.terminationConfirmed shouldBe false
      } finally {
        release.countDown()
        returned.await(5000L, TimeUnit.MILLISECONDS)
        Option(process.get).foreach(value => if (value.isAlive) value.destroyForcibly())
        intercept[IllegalStateException](driver.close())
        cleanup.close()
      }
    }

    "retain LaunchFailed when typed SBT times out after launcher submission" in {
      Given("an admitted SBT execution and a controlled delayed launcher under a finite launch timeout")
      val root = _sbt_root()
      val cleanup = new ProcessExecutionWorkArea(root)
      val workarea = new ProcessExecutionWorkArea(Files.createDirectory(root.resolve("workarea")))
      val calls = new AtomicInteger(0)
      val launcher = new LocalProcessLauncher {
        def startBlocking(command: Vector[String]): Process = throw new IOException("explicit cwd required")
        override def startBlocking(command: Vector[String], workingDirectory: Path, environment: Map[String, String]): Process = {
          calls.incrementAndGet()
          Thread.sleep(1000L)
          throw new IOException("delayed controlled launch")
        }
      }
      val execution = _sbt_execution(root, SbtOperation.Test, limits = _limits(launchtimeout = 100L))
      val events = new ConcurrentLinkedQueue[ProcessExecutionProgressEvent]()
      val observer = new ProcessExecutionProgress {
        def report(event: ProcessExecutionProgressEvent): Unit = { events.add(event); () }
      }
      val driver = new LocalProcessExecutionDriver("delayed-build", launcher, observer)
      try {
        When("both start variants submit a launch that cannot complete in time")
        val results = Vector(driver.startC(execution).flatMap(_.awaitC), driver.startC(execution, workarea).flatMap(_.awaitC))

        Then("timeout remains LaunchFailed and never establishes a confirmed unexecuted fact")
        results.foreach(_.toOption.map(_.termination) shouldBe Some(ProcessExecutionTermination.LaunchFailed))
        val observed = events.iterator().asScala.toVector
        observed.map(_.state) shouldBe Vector(ProcessExecutionProgressState.Launching, ProcessExecutionProgressState.Uncertain,
          ProcessExecutionProgressState.Launching, ProcessExecutionProgressState.Uncertain)
        observed.foreach { event =>
          event.pid shouldBe None
          event.termination shouldBe None
          event.exitCode shouldBe None
        }
        calls.get shouldBe 2
        driver.activeProcessCount shouldBe 0
        driver.activeHandleCount shouldBe 0
        driver.terminationConfirmed shouldBe false
      } finally { intercept[IllegalStateException](driver.close()); workarea.close(); cleanup.close() }
    }

    "retain the actual unconfirmed handle when driver closure races an already exited launch" in {
      Given("controlled launchers that close their driver after submission and return a completed process")
      val root = _sbt_root()
      val cleanup = new ProcessExecutionWorkArea(root)
      val workarea = new ProcessExecutionWorkArea(Files.createDirectory(root.resolve("workarea")))
      val execution = _sbt_execution(root, SbtOperation.Test)
      val calls = new ConcurrentLinkedQueue[(Vector[String], Path, Map[String, String])]()
      val drivers = Vector.fill(2) {
        val reference = new AtomicReference[LocalProcessExecutionDriver]()
        val delegate = _sbt_launcher(calls, succeed = true)
        val launcher = new LocalProcessLauncher {
          def startBlocking(command: Vector[String]): Process = throw new IOException("explicit cwd required")
          override def startBlocking(command: Vector[String], workingDirectory: Path, environment: Map[String, String]): Process = {
            intercept[IllegalStateException](reference.get.close())
            delegate.startBlocking(command, workingDirectory, environment)
          }
        }
        val driver = new LocalProcessExecutionDriver("closing-build", launcher)
        reference.set(driver)
        driver
      }
      try {
        When("each start variant observes closure only after its launcher has been entered")
        val results = Vector(drivers.head.startC(execution), drivers.last.startC(execution, workarea)).map(_.flatMap(_.awaitC))

        Then("the returned handle preserves captures and uncertainty rather than claiming that a submitted process never started")
        results.foreach(_.toOption.map(_.termination) shouldBe Some(ProcessExecutionTermination.TerminationUnconfirmed))
        calls should have size 2
        drivers.foreach { driver =>
          driver.activeProcessCount shouldBe 0
          driver.activeHandleCount shouldBe 0
        }
      } finally { drivers.foreach(driver => intercept[IllegalStateException](driver.close())); workarea.close(); cleanup.close() }
    }

    "send normal Git vectors with fixed environment and canonical workspace cwd through both start variants" in {
      Given("an admitted typed Git Head and a controlled launcher that records direct launch attempts")
      val fixture = GitExecutionSpecSupport.create()
      val calls = new ConcurrentLinkedQueue[(Vector[String], Path, Map[String, String])]()
      val driver = new LocalProcessExecutionDriver("controlled-git", _sbt_launcher(calls))
      val workarea = new ProcessExecutionWorkArea(Files.createDirectory(fixture.root.resolve("driver-area")))
      val execution = GitExecutionAdmission.resolveC(fixture.context, fixture.target, GitOperation.Head).toOption.get
      try {
        When("the direct and WorkArea variants start the same admitted typed execution")
        val results = Vector(driver.startC(execution), driver.startC(execution, workarea)).map(_.flatMap(_.awaitC))
        Then("both reach the normal Git executable once with no wrapper, fixed argv, environment and actual checkout")
        results.foreach(_.toOption.map(_.termination) shouldBe Some(ProcessExecutionTermination.LaunchFailed))
        val recorded = calls.iterator().asScala.toVector
        recorded should have size 2
        recorded.foreach { case (command, cwd, environment) =>
          command shouldBe Vector(Paths.get("/usr/bin/git").toRealPath().toString) ++ GitProgramDefinition.prefix ++
            Vector("rev-parse", "--verify", "HEAD^{commit}")
          cwd shouldBe fixture.checkout.toRealPath()
          environment shouldBe Map("PATH" -> "/usr/bin:/bin") ++ GitProgramDefinition.fixedEnvironment
        }
        driver.activeHandleCount shouldBe 0
        driver.activeProcessCount shouldBe 0
      } finally { intercept[IllegalStateException](driver.close()); workarea.close(); fixture.close() }
    }

    "deny Git binding invalidation and request override before either launcher entry" in {
      Given("an admitted Git Head, a forged request override and a binding invalidated after admission")
      val fixture = GitExecutionSpecSupport.create()
      val calls = new ConcurrentLinkedQueue[(Vector[String], Path, Map[String, String])]()
      val driver = new LocalProcessExecutionDriver("invalid-git", _sbt_launcher(calls))
      val workarea = new ProcessExecutionWorkArea(Files.createDirectory(fixture.root.resolve("driver-area")))
      val execution = GitExecutionAdmission.resolveC(fixture.context, fixture.target, GitOperation.Head).toOption.get
      val forged = execution.copy(request = execution.request.copy(arguments = Vector("--help")))
      try {
        When("the driver receives a non-template argument and then the original root is moved before both starts")
        val argument = driver.startC(forged, workarea)
        Files.move(fixture.checkout, fixture.root.resolve("moved-checkout"))
        val roots = Vector(driver.startC(execution), driver.startC(execution, workarea))
        Then("all prelaunch checks fail without any controlled launcher call or live process resource")
        argument.isFaillure shouldBe true
        roots.foreach(_.isFaillure shouldBe true)
        calls shouldBe empty
        driver.activeHandleCount shouldBe 0
        driver.activeProcessCount shouldBe 0
      } finally { driver.close(); workarea.close(); fixture.close() }
    }

    "reclaim normal Git handles and captures after bounded output termination" in {
      Given("an actual temporary Git repository and a finite stdout bound smaller than its root output")
      val fixture = GitExecutionSpecSupport.create()
      GitExecutionSpecSupport.setup(fixture.checkout, "init", "--initial-branch=main")
      val driver = new LocalProcessExecutionDriver()
      val admitted = GitExecutionAdmission.resolveC(fixture.context, fixture.target, GitOperation.Root).toOption.get
      val bounded = admitted.copy(effectiveLimits = admitted.effectiveLimits.copy(stdoutBytes = Some(1L)))
      try {
        When("the normal direct Git process exceeds its bounded stdout capture")
        val result = driver.startC(bounded).flatMap(_.awaitC)
        Then("the shared lifecycle returns an incomplete bounded capture and removes every active handle")
        result.toOption.get.termination shouldBe ProcessExecutionTermination.OutputLimitExceeded(ProcessExecutionStream.Stdout)
        result.toOption.get.stdout.truncated shouldBe true
        result.toOption.get.stdout.content.size shouldBe 1
        driver.activeHandleCount shouldBe 0
        driver.activeProcessCount shouldBe 0
      } finally { driver.close(); fixture.close() }
    }

    "send fixed Compile, Test and FixCheck vectors with the admitted checkout cwd through both start variants" in {
      Given("tagged build definitions and a controlled launcher that records attempts without starting SBT")
      val root = _sbt_root()
      val cleanup = new ProcessExecutionWorkArea(root)
      val workarea = new ProcessExecutionWorkArea(Files.createDirectory(root.resolve("workarea")))
      val calls = new ConcurrentLinkedQueue[(Vector[String], Path, Map[String, String])]()
      val driver = new LocalProcessExecutionDriver("controlled-build", _sbt_launcher(calls))
      val executions = Vector(SbtOperation.Compile, SbtOperation.Test, SbtOperation.FixCheck).map(_sbt_execution(root, _))
      try {
        When("each semantic operation uses the direct and UnitOfWork WorkArea driver overloads")
        val results = executions.flatMap { execution =>
          Vector(driver.startC(execution).flatMap(_.awaitC), driver.startC(execution, workarea).flatMap(_.awaitC))
        }

        Then("the controlled launcher receives only the fixed vector, fixed environment and actual checkout")
        results.map(_.toOption.map(_.termination)) shouldBe Vector.fill(6)(Some(ProcessExecutionTermination.LaunchFailed))
        val recorded = calls.iterator().asScala.toVector
        recorded.map(_._2) shouldBe Vector.fill(6)(root.resolve("checkout").toRealPath())
        recorded.map(_._1.last) shouldBe Vector("compile", "compile", "test", "test", "fixCheck", "fixCheck")
        recorded.foreach { case (command, _, environment) =>
          command shouldBe Vector(Paths.get("/usr/bin/true").toRealPath().toString, "--batch",
            "-Dsbt.server.autostart=false", "-Dsbt.supershell=false", "-Dsbt.color=false",
            command.last)
          environment shouldBe Map("TEXTUS_BUILD_PROFILE" -> "controlled")
        }
        driver.activeProcessCount shouldBe 0
        driver.activeHandleCount shouldBe 0
      } finally {
        intercept[IllegalStateException](driver.close())
        workarea.close()
        cleanup.close()
      }
    }

    "keep generic working directories relative to the existing WorkArea" in {
      Given("a generic admitted probe with a nested WorkArea cwd and the same controlled launcher")
      val root = _sbt_root()
      val workarea = new ProcessExecutionWorkArea(root)
      val calls = new ConcurrentLinkedQueue[(Vector[String], Path, Map[String, String])]()
      val driver = new LocalProcessExecutionDriver("controlled-generic", _sbt_launcher(calls))
      val execution = _execution(Vector("streams", "literal"),
        workingdirectory = Some(WorkAreaRelativePath.parseC("nested").toOption.get))
      try {
        When("the generic execution starts through the WorkArea overload")
        val result = driver.startC(execution, workarea).flatMap(_.awaitC)

        Then("its working directory still resolves under the WorkArea and its arguments are unchanged")
        result.toOption.map(_.termination) shouldBe Some(ProcessExecutionTermination.LaunchFailed)
        calls.iterator().asScala.toVector.map(_._2) shouldBe Vector(root.resolve("nested"))
        calls.iterator().asScala.toVector.map(_._1) shouldBe Vector(_java_path +: execution.effectiveArguments)
      } finally {
        intercept[IllegalStateException](driver.close())
        workarea.close()
      }
    }

    "reject a retargeted workspace before either launcher entry and confirm subsequent driver closure" in {
      Given("an admitted configured root symlink later pointing at a different checkout")
      val root = _sbt_root()
      val cleanup = new ProcessExecutionWorkArea(root)
      val first = Files.createDirectory(root.resolve("first"))
      val second = Files.createDirectory(root.resolve("second"))
      val configured = Files.createSymbolicLink(root.resolve("configured"), first)
      val execution = _sbt_execution(root, SbtOperation.Test, Some(configured))
      val workarea = new ProcessExecutionWorkArea(Files.createDirectory(root.resolve("workarea")))
      val calls = new ConcurrentLinkedQueue[(Vector[String], Path, Map[String, String])]()
      val driver = new LocalProcessExecutionDriver("retargeted-build", _sbt_launcher(calls))
      Files.delete(configured)
      Files.createSymbolicLink(configured, second)
      try {
        When("both driver overloads receive the retargeted binding and the driver then closes")
        val direct = driver.startC(execution)
        val scoped = driver.startC(execution, workarea)
        driver.close()
        val closed = driver.startC(execution).flatMap(_.awaitC)

        Then("binding checks fail before the launcher and a subsequent closed-driver start is confirmed unexecuted")
        Vector(direct, scoped).foreach(_.isFaillure shouldBe true)
        closed.toOption.map(_.termination) shouldBe Some(ProcessExecutionTermination.NotStarted)
        calls shouldBe empty
        driver.activeProcessCount shouldBe 0
        driver.activeHandleCount shouldBe 0
        Files.isDirectory(first) shouldBe true
        Files.isDirectory(second) shouldBe true
      } finally {
        driver.close()
        workarea.close()
        cleanup.close()
      }
    }

    "reject every mixed WorkArea input and request override for a tagged build before launch" in {
      Given("admitted Test and FixCheck intents and forged requests carrying argv, cwd, stdin, files, trees or outputs")
      val root = _sbt_root()
      val cleanup = new ProcessExecutionWorkArea(root)
      val execution = _sbt_execution(root, SbtOperation.Test)
      val executions = Vector(execution, _sbt_execution(root, SbtOperation.FixCheck))
      val workarea = new ProcessExecutionWorkArea(Files.createDirectory(root.resolve("workarea")))
      val path = WorkAreaRelativePath.parseC("input.txt").toOption.get
      val name = ProcessArtifactName.parseC("input").toOption.get
      val file = ProcessExecutionInputFile.createC(name, path, Vector(1.toByte), 16L).toOption.get
      val output = ProcessExecutionOutputDeclaration.createC(name, path, ProcessArtifactKind.File, 16L).toOption.get
      val reference = ResourceTreeReference.parseC("fixtures").toOption.get
      val treelimits = ResourceTreeLimits(maxDepth = 1, maxEntries = 1, maxFileBytes = 16L, maxTotalBytes = 16L)
      val entry = ResourceTreeEntry.createC("input.txt", Vector(1.toByte)).toOption.get
      val snapshot = ResourceTreeAccess.inMemory(Map(reference -> Vector(entry))).snapshot(reference, treelimits).toOption.get
      val tree = ProcessExecutionResourceTreeInput.createC(snapshot, path).toOption.get
      val requests = Vector(
        execution.request.copy(arguments = Vector("runMain hostile.Main")),
        execution.request.copy(workingDirectory = Some(path)),
        execution.request.copy(input = ProcessExecutionInput.Bytes(Vector(1.toByte))),
        execution.request.copy(input = ProcessExecutionInput.WorkAreaFile(path)),
        execution.request.copy(inputFiles = Vector(file)),
        execution.request.copy(resourceTrees = Vector(tree)),
        execution.request.copy(outputs = Vector(output)),
        execution.request.copy(requestedLimits = ProcessExecutionLimits(stdoutBytes = Some(8L)))
      )
      val calls = new ConcurrentLinkedQueue[(Vector[String], Path, Map[String, String])]()
      val driver = new LocalProcessExecutionDriver("mixed-build", _sbt_launcher(calls))
      try {
        When("program policy and both local driver overloads receive the unsupported mixed inputs")
        val emptyresults = executions.map(execution => execution.definition.validateRequestC(execution.request, execution.effectiveLimits))
        val policyresults = executions.flatMap(execution => requests.map(execution.definition.validateRequestC(_, execution.effectiveLimits)))
        val driverresults = executions.flatMap { execution => requests.flatMap { request =>
          val changed = execution.copy(request = request)
          Vector(driver.startC(changed), driver.startC(changed, workarea))
        }
        }

        Then("every mixed request is denied without a launcher call or checkout projection")
        emptyresults.foreach(_.isSuccess shouldBe true)
        policyresults.foreach(_.isFaillure shouldBe true)
        driverresults.foreach(_.isFaillure shouldBe true)
        calls shouldBe empty
        Files.exists(root.resolve("checkout").resolve(path.value)) shouldBe false
        driver.activeProcessCount shouldBe 0
        driver.activeHandleCount shouldBe 0
      } finally {
        driver.close()
        workarea.close()
        cleanup.close()
      }
    }

    "launch an approved argument vector directly and drain stdout and stderr concurrently" in {
      Given("a local JVM probe and a literal value that a shell would normally expand")
      val execution = _execution(Vector("streams", "$HOME"))
      val events = new ConcurrentLinkedQueue[ProcessExecutionProgressEvent]()
      val observer = new ProcessExecutionProgress {
        def report(event: ProcessExecutionProgressEvent): Unit = { events.add(event); () }
      }
      val driver = new LocalProcessExecutionDriver(progress = observer)

      When("the runtime starts the resolved capability-bound execution without a shell")
      val result = try {
        for {
          handle <- driver.startC(execution)
          completed <- handle.awaitC
        } yield completed
      } finally {
        driver.close()
      }

      Then("the probe receives the literal argument and both independently captured streams")
      result.toOption.map(_.termination) shouldBe Some(ProcessExecutionTermination.Exited(0))
      result.toOption.map(x => _text(x.stdout)) shouldBe Some("stdout:$HOME")
      result.toOption.map(x => _text(x.stderr)) shouldBe Some("stderr")
      events shouldBe empty
      driver.activeProcessCount shouldBe 0
      driver.activeHandleCount shouldBe 0
    }

    "retain exact separate outputs over many short reads at their respective limits" in {
      Given("two different binary streams whose reads return less than the driver's buffer")
      val stdout = Array.tabulate[Byte](19229)(i => i.toByte)
      val stderr = Array.tabulate[Byte](9907)(i => (-i).toByte)
      def short(bytes: Array[Byte], maximum: Int) = new ByteArrayInputStream(bytes) {
        override def read(buffer: Array[Byte], offset: Int, length: Int): Int =
          super.read(buffer, offset, math.min(maximum, length))
      }
      val launcher = new LocalProcessLauncher {
        def startBlocking(command: Vector[String]): Process = new Process {
          def getInputStream = short(stdout, 37)
          def getErrorStream = short(stderr, 91)
          def getOutputStream = new ByteArrayOutputStream()
          def waitFor(): Int = 0
          def exitValue(): Int = 0
          def destroy(): Unit = ()
        }
      }
      val driver = new LocalProcessExecutionDriver("short-reads", launcher)
      try {
        When("the driver drains both streams and observes EOF at the byte ceilings")
        val execution = _execution(Vector("streams", "literal"),
          _limits(stdoutbytes = stdout.length.toLong, stderrbytes = stderr.length.toLong))
        val handle = driver.startC(execution).toOption.get
        val observed = handle.awaitC.toOption.get
        Then("each completed capture agrees exactly with its source in order, count and limit status")
        observed.termination shouldBe ProcessExecutionTermination.Exited(0)
        observed.stdout shouldBe ProcessExecutionCapture(stdout.toVector, stdout.length.toLong, truncated = false)
        observed.stderr shouldBe ProcessExecutionCapture(stderr.toVector, stderr.length.toLong, truncated = false)
        (handle.awaitC.toOption.get eq observed) shouldBe true
      } finally driver.close()
    }

    "return stable prefixes when the process exit is observed before both stream readers finish" in {
      Given("each reader has captured a known prefix and remains blocked waiting for further input")
      val reading = new CountDownLatch(2)
      val resume = new CountDownLatch(1)
      def held(bytes: Array[Byte]) = new ByteArrayInputStream(bytes) {
        override def read(buffer: Array[Byte], offset: Int, length: Int): Int = {
          val read = super.read(buffer, offset, length)
          if (read < 0) {
            reading.countDown()
            resume.await()
          }
          read
        }
      }
      val launcher = new LocalProcessLauncher {
        def startBlocking(command: Vector[String]): Process = new Process {
          def getInputStream = held(Array[Byte](11, 22, 33))
          def getErrorStream = held(Array[Byte](44, 55))
          def getOutputStream = new ByteArrayOutputStream()
          def waitFor(): Int = 0
          def exitValue(): Int = 0
          def destroy(): Unit = ()
        }
      }
      val driver = new LocalProcessExecutionDriver("blocked-reader", launcher)
      try {
        val execution = _execution(Vector("streams", "literal"), _limits(executiontimeout = 250L))
        val handle = driver.startC(execution).toOption.get
        reading.await(3L, TimeUnit.SECONDS) shouldBe true
        When("await reaches its deadline before the readers can return a completed capture")
        val result = handle.awaitC.toOption.get
        resume.countDown()
        Then("the stable captures keep exact prefixes and the driver does not claim a successful exit")
        result.termination shouldBe ProcessExecutionTermination.TerminationUnconfirmed
        result.stdout shouldBe ProcessExecutionCapture(Vector[Byte](11, 22, 33), 3L, truncated = false)
        result.stderr shouldBe ProcessExecutionCapture(Vector[Byte](44, 55), 2L, truncated = false)
        (handle.awaitC.toOption.get eq result) shouldBe true
        driver.terminationConfirmed shouldBe false
      } finally {
        resume.countDown()
        try driver.close()
        catch { case _: IllegalStateException if !driver.terminationConfirmed => () }
      }
    }

    Vector(17, 65).foreach { size =>
      s"capture ${size} MiB with exact bytes from a real process" taggedAs(org.scalatest.tagobjects.Slow) in {
        Given("a real local child emitting deterministic binary stdout and separate stderr")
        val bytes = size.toLong * 1024L * 1024L
        val execution = _execution(Vector("capture", bytes.toString),
          _limits(stdoutbytes = bytes, executiontimeout = 180000L))
        val driver = new LocalProcessExecutionDriver()
        val root = _sbt_root()
        val cleanup = new ProcessExecutionWorkArea(root)
        try {
          When("the admitted driver captures the whole process")
          val result = driver.startC(execution).flatMap(_.awaitC).toOption.get
          Then("the exact bounded capture is complete and the other stream is intact")
          result.termination shouldBe ProcessExecutionTermination.Exited(0)
          result.stdout.byteCount shouldBe bytes
          result.stdout.content.size.toLong shouldBe bytes
          result.stdout.truncated shouldBe false
          val iterator = result.stdout.content.iterator
          var offset = 0
          while (iterator.hasNext && iterator.next() == (offset % 8191 % 251).toByte) offset += 1
          offset.toLong shouldBe bytes
          _text(result.stderr) shouldBe "capture complete"
          result.stderr.byteCount shouldBe 16L
          result.stderr.truncated shouldBe false
          val owner = ProcessExecutionOwner("capture-fixture@default", "User", "fixture")
          val id = ProcessExecutionId.generateC(java.time.Instant.EPOCH,
            org.goldenport.cncf.context.IdGenerationContext.default(
              org.goldenport.cncf.context.IdGenerationContext.DEFAULT_NAMESPACE)).toOption
            .getOrElse(fail("Expected a canonical fixture execution ID"))
          val directory = root.resolve("retained")
          val store = new ProcessExecutionCompletionStore(directory)
          val codec = ProcessCompletionContextCodec.empty
          When("a fresh store reads a bounded interval within the large output")
          store.saveC(owner, id, result, None, codec).isSuccess shouldBe true
          val reader = new ProcessExecutionCompletionStore(directory)
          val retained = reader.lookupC(owner, id, codec).toOption.get match {
            case ProcessCompletionState.Completed(value) => value
            case other => fail(s"Expected a complete retained capture: $other")
          }
          Then("the same 17 or 65 MiB is stored once and only the requested bytes are returned")
          retained.stdout.retainedBytes shouldBe bytes
          val retaineddirectory = store.recordDirectoryC(owner, id).toOption
            .getOrElse(fail("Expected a valid completion directory"))
          Files.size(retaineddirectory.resolve("stdout")) shouldBe bytes
          val start = 65534
          reader.readRangeC(owner, retained.stdout.reference, start.toLong, 7).toOption shouldBe
            Some(ProcessOutputRange.Bytes(result.stdout.content.slice(start, start + 7)))
          reader.readRangeC(owner, retained.stderr.reference, 0L, 32).toOption shouldBe
            Some(ProcessOutputRange.Bytes(result.stderr.content))
          info(s"capture bytes=${bytes} stderrBytes=${result.stderr.byteCount} elapsedMillis=${result.elapsedMillis}")
        } finally { driver.close(); cleanup.close() }
      }
    }

    "supply only fixed runtime-owned environment values after clearing ambient process state" in {
      Given("a local JVM probe and a Process definition with one fixed environment binding")
      val execution = _execution(
        Vector("environment", "TEXTUS_TEST_VALUE"),
        environment = Map("TEXTUS_TEST_VALUE" -> "runtime-owned")
      )
      val driver = new LocalProcessExecutionDriver()

      When("the runtime starts the resolved execution without a caller environment map")
      val result = try {
        for {
          handle <- driver.startC(execution)
          completed <- handle.awaitC
        } yield completed
      } finally {
        driver.close()
      }

      Then("the child receives the fixed runtime value and no component request controls environment")
      result.toOption.map(x => _text(x.stdout)) shouldBe Some("runtime-owned")
      classOf[ProcessExecutionRequest].getDeclaredFields.map(_.getName) should not contain "environment"
    }

    "reject a controlled launcher that has not opted into fixed runtime environment bindings" in {
      Given("a legacy controlled launcher and a Process definition with a fixed environment binding")
      val calls = new AtomicInteger(0)
      val launcher = new LocalProcessLauncher {
        def startBlocking(command: Vector[String]): Process = {
          calls.incrementAndGet()
          throw new IOException("legacy launcher should not receive an environment-bound launch")
        }
      }
      val execution = _execution(
        Vector("streams", "literal"),
        environment = Map("TEXTUS_TEST_VALUE" -> "runtime-owned")
      )
      val driver = new LocalProcessExecutionDriver("legacy-local-process", launcher)

      When("the runtime starts the environment-bound execution")
      val result = try {
        for {
          handle <- driver.startC(execution)
          completed <- handle.awaitC
        } yield completed
      } finally {
        intercept[IllegalStateException](driver.close())
      }

      Then("the launcher fails before its environment-oblivious method can run")
      result.toOption.map(_.termination) shouldBe Some(ProcessExecutionTermination.LaunchFailed)
      calls.get shouldBe 0
    }

    "retain provider-interpretable non-zero exits without converting them to framework failure" in {
      Given("generated non-zero exit codes for an approved local probe")
      val property = Prop.forAll(_exit_codes) { exitcode =>
        val driver = new LocalProcessExecutionDriver()
        val result = try {
          for {
            handle <- driver.startC(_execution(Vector("exit", exitcode.toString)))
            completed <- handle.awaitC
          } yield completed
        } finally {
          driver.close()
        }
        result.toOption.exists(_.termination == ProcessExecutionTermination.Exited(exitcode)) &&
        driver.activeProcessCount == 0 &&
        driver.activeHandleCount == 0
      }

      When("each process completes with its requested exit code")
      val checked = Test.check(Test.Parameters.default.withMinSuccessfulTests(8), property)

      Then("each outcome remains a successful Process Execution terminal result")
      checked.passed shouldBe true
    }

    "terminate a timed out process and remove it from runtime tracking" in {
      Given("a long-running local probe under a short execution timeout")
      val execution = _execution(
        Vector("sleep", "10000"),
        _limits(executiontimeout = 50L, terminationgrace = 100L)
      )
      val driver = new LocalProcessExecutionDriver()

      When("the handle is awaited beyond its effective execution timeout")
      val result = try {
        for {
          handle <- driver.startC(execution)
          completed <- handle.awaitC
        } yield completed
      } finally {
        driver.close()
      }

      Then("the process receives termination and no active process remains")
      result.toOption.map(_.termination) shouldBe Some(ProcessExecutionTermination.TimedOut)
      result.toOption.exists(_.elapsedMillis < 1000L) shouldBe true
      driver.activeProcessCount shouldBe 0
      driver.activeHandleCount shouldBe 0
    }

    "cancel an active process idempotently and return a cancelled terminal result" in {
      Given("a long-running local probe with a started Process Execution handle")
      val execution = _execution(Vector("sleep", "10000"))
      val driver = new LocalProcessExecutionDriver()

      When("runtime cancellation is requested repeatedly before awaiting completion")
      val result = try {
        for {
          handle <- driver.startC(execution)
          _ <- handle.cancelC
          _ <- handle.cancelC
          completed <- handle.awaitC
        } yield completed
      } finally {
        driver.close()
      }

      Then("cancellation terminates the process once and removes it from tracking")
      result.toOption.map(_.termination) shouldBe Some(ProcessExecutionTermination.Cancelled)
      driver.activeProcessCount shouldBe 0
      driver.activeHandleCount shouldBe 0
    }

    "close an unawaited handle without retaining a process or worker lifecycle" in {
      Given("a started long-running local process whose caller abandons the handle")
      val execution = _execution(Vector("sleep", "10000"))
      val driver = new LocalProcessExecutionDriver()
      val handle = driver.startC(execution).toOption.get

      When("the runtime driver itself is closed")
      driver.close()

      Then("the active process and its local handle are both removed")
      driver.activeProcessCount shouldBe 0
      driver.activeHandleCount shouldBe 0
      handle.cancelC.isSuccess shouldBe true
    }

    "refuse a new local process request after driver lifecycle closure" in {
      Given("a closed local Process Execution driver")
      val driver = new LocalProcessExecutionDriver()
      driver.close()

      When("a resolved execution is submitted after closure")
      val result = driver.startC(_execution(Vector("streams", "literal")))

      Then("the runtime returns a structured unavailable-driver failure without retaining work")
      result.isFaillure shouldBe true
      driver.activeProcessCount shouldBe 0
      driver.activeHandleCount shouldBe 0
    }

    "bound either flooding output stream while still draining it to terminal completion" in {
      Given("generated stdout/stderr flooding probes and independent small capture limits")
      val property = Prop.forAll(_flooding_streams) { case (argument, stream) =>
        val execution = _execution(
          Vector(argument),
          _limits(stdoutbytes = 128L, stderrbytes = 128L, executiontimeout = 5000L, terminationgrace = 100L)
        )
        val driver = new LocalProcessExecutionDriver()
        val result = try {
          for {
            handle <- driver.startC(execution)
            completed <- handle.awaitC
          } yield completed
        } finally {
          driver.close()
        }
        val capture = result.toOption.map { value =>
          if (stream == ProcessExecutionStream.Stdout) value.stdout else value.stderr
        }
        result.toOption.exists(_.termination == ProcessExecutionTermination.OutputLimitExceeded(stream)) &&
        capture.contains(ProcessExecutionCapture(Vector.fill(128)('x'.toByte), 128L, truncated = true)) &&
        driver.activeProcessCount == 0 &&
        driver.activeHandleCount == 0
      }

      When("each bounded reader reaches its independent stream limit")
      val checked = Test.check(Test.Parameters.default.withMinSuccessfulTests(8), property)

      Then("the terminal result identifies the limited stream and retains only its bounded capture")
      checked.passed shouldBe true
    }

    "apply launch timeout before a delayed runtime launcher can create a process" in {
      Given("a controlled launcher that does not return before the launch timeout")
      val launcher = new LocalProcessLauncher {
        def startBlocking(command: Vector[String]): Process = {
          Thread.sleep(1000L)
          throw new IOException("delayed launch")
        }
      }
      val execution = _execution(Vector("streams", "literal"), _limits(launchtimeout = 25L))
      val driver = new LocalProcessExecutionDriver("slow-local-process", launcher)

      When("the runtime starts the execution through the delayed launcher")
      val result = try {
        for {
          handle <- driver.startC(execution)
          completed <- handle.awaitC
        } yield completed
      } finally {
        intercept[IllegalStateException](driver.close())
      }

      Then("launch timeout is a terminal process outcome and no process is retained")
      result.toOption.map(_.termination) shouldBe Some(ProcessExecutionTermination.LaunchFailed)
      driver.activeProcessCount shouldBe 0
      driver.activeHandleCount shouldBe 0
    }

    "reject WorkArea-dependent requests that bypass the runtime-owned WorkArea" in {
      Given("an admitted request whose input requires a runtime-owned WorkArea")
      val path = WorkAreaRelativePath.parseC("input/request.json").toOption.get
      val execution = _execution(Vector("streams", "literal"), input = ProcessExecutionInput.WorkAreaFile(path))
      val driver = new LocalProcessExecutionDriver()

      When("the local driver is asked to start the request without the WorkArea overload")
      val result = try {
        driver.startC(execution)
      } finally {
        driver.close()
      }

      Then("it reports a structured unsupported policy result without starting a process")
      result.isFaillure shouldBe true
      driver.activeProcessCount shouldBe 0
      driver.activeHandleCount shouldBe 0
    }

    "reject admitted resource trees when the WorkArea overload is bypassed" in {
      Given("an admitted logical resource tree on an otherwise resolved local Process request")
      val reference = ResourceTreeReference.parseC("fixtures").toOption.get
      val target = WorkAreaRelativePath.parseC("fixtures").toOption.get
      val limits = ResourceTreeLimits(maxDepth = 1, maxEntries = 1, maxFileBytes = 16L, maxTotalBytes = 16L)
      val entry = ResourceTreeEntry.createC("request.txt", Vector(1.toByte)).toOption.get
      val snapshot = ResourceTreeAccess.inMemory(Map(reference -> Vector(entry))).snapshot(reference, limits).toOption.get
      val tree = ProcessExecutionResourceTreeInput.createC(snapshot, target).toOption.get
      val execution = _execution(
        Vector("streams", "literal"),
        resourceTrees = Vector(tree),
        allowedresourcetrees = Map(reference -> limits)
      )
      val driver = new LocalProcessExecutionDriver()

      When("the driver is called without the runtime-owned WorkArea")
      val result = try {
        driver.startC(execution)
      } finally {
        driver.close()
      }

      Then("the driver rejects the tree rather than creating a host-materialized input")
      result.isFaillure shouldBe true
      driver.activeProcessCount shouldBe 0
      driver.activeHandleCount shouldBe 0
    }

    "run against an execution WorkArea without exposing host paths in logical artifacts" in {
      Given("a runtime-owned WorkArea, a declared output, and a WorkArea-backed stdin file")
      val inputpath = WorkAreaRelativePath.parseC("input/request.txt").toOption.get
      val outputpath = WorkAreaRelativePath.parseC("output/result.txt").toOption.get
      val artifactname = ProcessArtifactName.parseC("result").toOption.get
      val output = ProcessExecutionOutputDeclaration.createC(
        artifactname,
        outputpath,
        ProcessArtifactKind.File,
        16L
      ).toOption.get
      val workspace = ProcessExecutionWorkArea.allocateC(WorkAreaSpace.create(RuntimeConfig.default)).toOption.get
      Files.createDirectories(workspace.root.resolve("input"))
      Files.write(workspace.root.resolve(inputpath.value), "request".getBytes(StandardCharsets.UTF_8))
      val execution = _execution(
        Vector("copy-stdin-to-file", outputpath.value),
        input = ProcessExecutionInput.WorkAreaFile(inputpath),
        outputs = Vector(output)
      )
      val driver = new LocalProcessExecutionDriver()

      When("the local driver is supplied the UnitOfWork-owned WorkArea")
      val result = try {
        for {
          handle <- driver.startC(execution, workspace)
          completed <- handle.awaitC
        } yield completed
      } finally {
        driver.close()
        workspace.close()
      }

      Then("the process uses the scoped working directory and returns only bounded logical metadata")
      result.toOption.map(_.termination) shouldBe Some(ProcessExecutionTermination.Exited(0))
      result.toOption.map(_.artifacts.map(_.name.print)) shouldBe Some(Vector("result"))
      result.toOption.map(_.artifacts.map(_.byteCount)) shouldBe Some(Vector(7L))
      result.toOption.map(_.artifacts.toString).getOrElse("") should not include workspace.root.toString
      Files.exists(workspace.root) shouldBe false
    }

    "resolve declared output paths beneath an explicitly selected WorkArea working directory" in {
      Given("an execution with a nested WorkArea working directory and a relative declared output")
      val workingdirectory = WorkAreaRelativePath.parseC("work").toOption.get
      val outputpath = WorkAreaRelativePath.parseC("result.txt").toOption.get
      val artifactname = ProcessArtifactName.parseC("result").toOption.get
      val output = ProcessExecutionOutputDeclaration.createC(
        artifactname,
        outputpath,
        ProcessArtifactKind.File,
        16L
      ).toOption.get
      val workspace = ProcessExecutionWorkArea.allocateC(WorkAreaSpace.create(RuntimeConfig.default)).toOption.get
      val execution = _execution(
        Vector("write-file", outputpath.value, "ok"),
        outputs = Vector(output),
        workingdirectory = Some(workingdirectory)
      )
      val driver = new LocalProcessExecutionDriver()

      When("the process writes its output relative to the selected directory")
      val result = try {
        for {
          handle <- driver.startC(execution, workspace)
          completed <- handle.awaitC
        } yield completed
      } finally {
        driver.close()
        workspace.close()
      }

      Then("artifact collection resolves the declared path beneath that directory")
      result.toOption.map(_.termination) shouldBe Some(ProcessExecutionTermination.Exited(0))
      result.toOption.map(_.artifacts.map(_.name.print)) shouldBe Some(Vector("result"))
      result.toOption.map(_.artifacts.map(_.byteCount)) shouldBe Some(Vector(2L))
      Files.exists(workspace.root) shouldBe false
    }
  }

  private def _await_condition(condition: => Boolean, millis: Long): Unit = {
    val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(millis)
    while (!condition && System.nanoTime() < deadline) Thread.sleep(1L)
    if (!condition) throw new IllegalStateException("owned process fixture did not reach the required lifecycle state")
  }

  private def _sbt_root(): Path = {
    val base = Files.createDirectories(Paths.get("target", "sbt-local-driver-spec").toAbsolutePath)
    Files.createTempDirectory(base, "case-")
  }

  private def _sbt_launcher(
    calls: ConcurrentLinkedQueue[(Vector[String], Path, Map[String, String])],
    succeed: Boolean = false
  ): LocalProcessLauncher = new LocalProcessLauncher {
    def startBlocking(command: Vector[String]): Process =
      throw new IOException("controlled launcher requires an explicit working directory")

    override def startBlocking(command: Vector[String], workingDirectory: Path, environment: Map[String, String]): Process = {
      calls.add((command, workingDirectory, environment))
      if (succeed) new Process {
        def getInputStream = new ByteArrayInputStream(Array.emptyByteArray)
        def getErrorStream = new ByteArrayInputStream(Array.emptyByteArray)
        def getOutputStream = new ByteArrayOutputStream()
        def waitFor(): Int = 0
        def exitValue(): Int = 0
        def destroy(): Unit = ()
        override def isAlive(): Boolean = false
      }
      else throw new IOException("controlled launch failure; no host process is created")
    }
  }

  private def _sbt_executable(root: Path): Path = {
    val executable = Files.createFile(root.resolve("owned-sbt"))
    Files.setPosixFilePermissions(executable, PosixFilePermissions.fromString("rwx------"))
    executable
  }

  private def _sbt_execution(
    root: Path,
    operation: SbtOperation,
    configuredroot: Option[Path] = None,
    executable: Path = Paths.get("/usr/bin/true"),
    limits: ProcessExecutionLimits = _limits()
  ): ResolvedProcessExecution = {
    val checkout = configuredroot.getOrElse(Files.createDirectories(root.resolve("checkout")))
    val binding = WorkspaceBinding.createC(WorkspaceId.parseC("project").toOption.get, checkout).toOption.get
    val capability = ProcessCapabilityId.parseC("project-build").toOption.get
    val definition = SbtProgramDefinition.createC(binding, operation, capability, "project-build",
      executable, limits, Map("TEXTUS_BUILD_PROFILE" -> "controlled")).toOption.get
    val policy = ProcessExecutionPolicy.createC(Vector(definition)).toOption.get
    policy.resolveSbtC(definition, ProcessExecutionGrant(capability)).toOption.get
  }

  private def _execution(
    arguments: Vector[String],
    limits: ProcessExecutionLimits = _limits(),
    input: ProcessExecutionInput = ProcessExecutionInput.Empty,
    outputs: Vector[ProcessExecutionOutputDeclaration] = Vector.empty,
    workingdirectory: Option[WorkAreaRelativePath] = None,
    resourceTrees: Vector[ProcessExecutionResourceTreeInput] = Vector.empty,
    allowedresourcetrees: Map[ResourceTreeReference, ResourceTreeLimits] = Map.empty,
    environment: Map[String, String] = Map.empty,
    executable: String = _java_path,
    fixedarguments: Vector[String] = _fixed_arguments
  ): ResolvedProcessExecution = {
    val capability = ProcessCapabilityId.parseC("local-probe").toOption.get
    val definition = ProcessProgramDefinition.fromRuntimeC(
      capability,
      "local-probe",
      executable,
      fixedarguments,
      ProcessArgumentPolicy(fixedarguments, arguments.toSet),
      limits,
      outputs.map(_.name).toSet,
      allowsworkingdirectory = workingdirectory.nonEmpty,
      allowedresourcetrees = allowedresourcetrees,
      environment = environment
    ).toOption.get
    val policy = ProcessExecutionPolicy.createC(Vector(definition)).toOption.get
    policy.resolveC(
      ProcessExecutionRequest(
        capability,
        arguments = arguments,
        input = input,
        workingDirectory = workingdirectory,
        outputs = outputs,
        resourceTrees = resourceTrees
      ),
      ProcessExecutionGrant(capability)
    ).toOption.get
  }

  private def _limits(
    launchtimeout: Long = 5000L,
    executiontimeout: Long = 5000L,
    terminationgrace: Long = 500L,
    stdoutbytes: Long = 65536L,
    stderrbytes: Long = 65536L
  ): ProcessExecutionLimits =
    ProcessExecutionLimits(
      launchTimeoutMillis = Some(launchtimeout),
      executionTimeoutMillis = Some(executiontimeout),
      terminationGraceMillis = Some(terminationgrace),
      stdinBytes = Some(65536L),
      stdoutBytes = Some(stdoutbytes),
      stderrBytes = Some(stderrbytes),
      argumentCount = Some(16L),
      argumentBytes = Some(65536L),
      artifactCount = Some(16L),
      artifactBytes = Some(65536L),
      workAreaBytes = Some(65536L)
    )

  private def _text(capture: ProcessExecutionCapture): String =
    new String(capture.content.toArray, "UTF-8")
}

/** Same-invocation capture semantics; synthetic reporter records never claim a real sbt execution.
 * @since   Dec. 12, 2026
 * @version Dec. 31, 2026
 */
final class SbtCompilerEvidenceSpec extends AnyWordSpec with Matchers with GivenWhenThen {
  import SbtCompilerEvidenceSpec.*

  "Same-invocation compiler evidence" should {
    "preserve legacy fixed arguments unless compiler evidence is explicitly requested" in _with_fixture { fixture =>
      Given("an admitted fixed Compile and its legacy empty request")
      val original = fixture.execution
      When("ordinary and opted-in preparation select the same admitted operation")
      val ordinary = SbtCompilerCapture.prepareC(original, false).toOption.get
      val selected = SbtCompilerCapture.prepareC(original, true).toOption.get
      Then("ordinary execution is identical and opted-in capture retains the final task, grant, limits and workspace")
      ordinary shouldBe original
      val arguments = selected.effectiveArguments
      arguments.dropRight(3) shouldBe original.effectiveArguments.dropRight(1)
      arguments.last shouldBe "compile"
      arguments.takeRight(2).head shouldBe "cncfCaptureCompilerInputs"
      val registration = arguments.takeRight(3).head
      registration should startWith("set Global / commands += Command.command(\"cncfCaptureCompilerInputs\")")
      registration.sliding("extracted.appendWithSession(settings, state)".length)
        .count(_ == "extracted.appendWithSession(settings, state)") shouldBe 1
      registration should include("(ref / Compile / compile / compileInputs) ~=")
      registration should include("(ref / Test / compile / compileInputs) ~=")
      registration should include("} ++ extracted.structure.allProjectRefs.map")
      arguments.count(_.startsWith("set Global / commands")) shouldBe 1
      arguments.exists(_.startsWith("set every ")) shouldBe false
      registration should not include ".value"
      registration should include("val snapshot = try {")
      registration should include("case scala.util.control.NonFatal(_) => None")
      registration should include("private var _inputs_emitted = false")
      registration should include("if (!_inputs_emitted) { emit(\"inputs\", inputs); _inputs_emitted = true }")
      registration should include("case None => _unavailable_(stage)")
      registration should include("_unavailable_(\"diagnostic-source\")")
      registration should include("file(path(v), true)")
      registration should include(SbtCompilerCapture.absentClasspathSha256)
      selected.request shouldBe original.request
      selected.effectiveLimits shouldBe original.effectiveLimits
      selected.definition.capability shouldBe original.definition.capability
      selected.definition._sbt_metadata.get.binding shouldBe original.definition._sbt_metadata.get.binding
    }

    "attribute TestCompile's upstream main error to the actual reporter inputs and retain it exactly" in _with_fixture { fixture =>
      Given("a synthetic main reporter error on the exact input bytes during an admitted TestCompile")
      val prepared = _prepare(fixture, SbtOperation.TestCompile)
      val configuration = _configuration(fixture)
      val native = _process(prepared, Vector(configuration), Vector(_diagnostic(configuration)))
      When("the normal typed decoder observes the actual failed native process record")
      val result = SbtExecutionAdmission.decode(SbtTarget(fixture.id, compilerEvidenceRequested = true),
        SbtOperation.TestCompile, prepared, native)
      val evidence = result.compilerEvidence.get
      Then("the request remains TestCompile while the failed compiler target is main and original failure is intact")
      result.outcome shouldBe SbtExecutionOutcome.Failed(1)
      result.processResult shouldBe native
      evidence.disposition shouldBe SbtCompilerEvidenceDisposition.Authoritative
      evidence.operation shouldBe SbtOperation.TestCompile
      evidence.configurations shouldBe Vector(configuration)
      evidence.configurations.head.sourceSet shouldBe "main"
      evidence.diagnostics.head.source shouldBe configuration.sources.head
      evidence.candidateDigest.length shouldBe 64
      SbtCompilerEvidence.decodeRetainedC(result.compilerEvidenceJson.get, native).toOption shouldBe Some(evidence)
    }

    "retain the original test command and distinguish compiler errors from test failures" in _with_fixture { fixture =>
      Given("the requested Test, ADMISSION, and multiple exact TestOnly suite tasks")
      val configuration = _configuration(fixture).copy(sourceSet = "test")
      val runs = Vector(
        SbtOperation.Test -> Vector("test"),
        SbtOperation.Test -> Vector("testAdmission"),
        SbtOperation.TestOnly -> Vector("testOnly example.FirstSpec", "testOnly example.SecondSpec")
      )
      runs.foreach { case (operation, tasks) =>
        val original = fixture.execution
        val metadata = original.definition._sbt_metadata.get.copy(operation = operation)
        val definition = ProcessProgramDefinition.fromSbtRuntimeC(original.definition.capability,
          original.definition.safeProgramIdentity, original.definition._executable_location,
          original.definition.fixedArguments.dropRight(1) ++ tasks, original.effectiveLimits,
          Map.empty, metadata).toOption.get
        When("the compiler capture observes the test command's actual failing Zinc task")
        val prepared = SbtCompilerCapture.prepareC(original.copy(definition = definition), true,
          Option.when(operation == SbtOperation.TestOnly)(tasks.size)).toOption.get
        val native = _process(prepared, Vector(configuration), Vector(_diagnostic(configuration)))
        val decoded = SbtExecutionAdmission.decode(SbtTarget(fixture.id, compilerEvidenceRequested = true),
          operation, prepared, native)
        Then("the original commands and typed test identity remain intact")
        prepared.effectiveArguments.takeRight(tasks.size) shouldBe tasks
        prepared.effectiveArguments.dropRight(tasks.size).last shouldBe "cncfCaptureCompilerInputs"
        val evidence = decoded.compilerEvidence.get
        evidence.disposition shouldBe SbtCompilerEvidenceDisposition.Authoritative
        evidence.operation shouldBe operation
        evidence.configurations.map(_.sourceSet) shouldBe Vector("test")
        SbtCompilerEvidence.decodeRetainedC(decoded.compilerEvidenceJson.get, native).toOption shouldBe Some(evidence)
        val assertion = _process(prepared, Vector.empty, Vector.empty)
          .copy(stdout = _capture("[info] ExampleSpec *** FAILED ***"))
        SbtCompilerCapture.assess(SbtTarget(fixture.id, compilerEvidenceRequested = true), operation,
          prepared, assertion).disposition shouldBe SbtCompilerEvidenceDisposition.Missing
      }
    }

    "retain new managed outputs from the failing invocation as guarded discovery inputs" in _with_fixture { fixture =>
      Given("a resolved managed resource root, with a separate explicitly declared input directory")
      val output = _external_layout(fixture)
      val managed = output.resource.getParent.getParent.resolve("resource_managed/test")
      val layout = io.circe.Json.fromValues(output.event.asArray.get.map(_.mapObject { fields =>
        val explicit = fields("protectedDirectories").get.asArray.get
        val resolved = io.circe.Json.fromString(managed.toString)
        fields.add("protectedDirectories", io.circe.Json.fromValues(explicit :+ resolved))
          .add("explicitDirectories", io.circe.Json.fromValues(explicit))
          .add("managedDirectories", io.circe.Json.arr(resolved))
      }))
      val prepared = _prepare(fixture, SbtOperation.TestCompile)
      When("the original failed compilation materializes its resource before returning")
      val materialized = Files.writeString(Files.createDirectories(managed).resolve("generated.txt"), "generated")
      val binding = prepared.definition._sbt_metadata.get.binding
      val relative = fixture.root.relativize(materialized).toString
      val entry = ScalaToolWorkspaceSnapshot.compilerPreparationObservationC(binding).toOption.get.entries
        .find(_.path == relative).get
      val captured = ScalaToolWorkspaceSnapshot.encodeOutputAdditionsC(Vector(entry)).toOption.get
      val native = _process(prepared, Vector(output.configuration), Vector(_diagnostic(output.configuration)),
        layouts = Vector(layout), managed = Some(captured))
      val evidence = _assess(fixture, prepared, native)
      Then("the receipt accepts only the new managed output and retains it for later comparison")
      evidence.disposition shouldBe SbtCompilerEvidenceDisposition.Authoritative
      evidence.outputScope.flatMap(_.materializedObservation) should not be empty
      SbtCompilerEvidence.decodeRetainedC(SbtCompilerEvidence.encode(evidence), native).toOption shouldBe Some(evidence)
      val scope = evidence.outputScope.get
      val stripped = scope.copy(materializedObservation = None)
      val preparation = ScalaToolWorkspaceSnapshot.decodeOutputBaselineC(scope.preparationObservation).toOption.get
      val beforedigest = ScalaToolWorkspaceSnapshot.projectOutputScopeC(preparation, stripped).toOption.get.digest
      SbtCompilerEvidence.decodeRetainedC(SbtCompilerEvidence.encode(evidence.copy(
        candidateDigest = beforedigest, outputScope = Some(stripped))), native).isSuccess shouldBe false
      ScalaToolWorkspaceSnapshot.outputObservationC(binding, scope).toOption.get.digest shouldBe evidence.candidateDigest
      Files.delete(materialized)
      ScalaToolWorkspaceSnapshot.outputObservationC(binding, scope).toOption.get.digest should not be evidence.candidateDigest

      When("the declared resource and managed root overlap")
      val crossed = io.circe.Json.fromValues(layout.asArray.get.map(_.mapObject { fields =>
        fields.add("explicitDirectories", fields("protectedDirectories").get)
      }))
      val blocked = _prepare(fixture, SbtOperation.TestCompile)
      Files.writeString(materialized, "generated again")
      val newentry = ScalaToolWorkspaceSnapshot.compilerPreparationObservationC(binding).toOption.get.entries
        .find(_.path == relative).get
      val replacement = ScalaToolWorkspaceSnapshot.encodeOutputAdditionsC(Vector(newentry)).toOption.get
      val unattested = _process(blocked, Vector(output.configuration), Vector(_diagnostic(output.configuration)), layouts = Vector(layout))
      _assess(fixture, blocked, unattested).disposition shouldBe SbtCompilerEvidenceDisposition.Stale
      val other = _process(blocked, Vector(output.configuration), Vector(_diagnostic(output.configuration)),
        layouts = Vector(crossed), managed = Some(replacement))
      _assess(fixture, blocked, other).disposition shouldBe SbtCompilerEvidenceDisposition.Stale
    }

    "reject configuration, operation, checkout and native-capture substitutions in retained evidence" in _with_fixture { fixture =>
      Given("complete synthetic reporter evidence and its original process capture")
      val prepared = _prepare(fixture, SbtOperation.Compile)
      val configuration = _configuration(fixture)
      val native = _process(prepared, Vector(configuration), Vector(_diagnostic(configuration)))
      val evidence = _assess(fixture, prepared, native)
      When("retained metadata changes without corresponding native observations")
      val mutations = Vector(evidence.copy(configurations = Vector(configuration.copy(scalacOptions = Vector("-different")))),
        evidence.copy(operation = SbtOperation.TestCompile), evidence.copy(workspaceRoot = fixture.root.resolve("other").toString),
        evidence.copy(candidateDigest = "0" * 64), evidence.copy(diagnostics = Vector(_diagnostic(configuration).copy(message = "other"))))
      Then("none of the altered assertions can be decoded as authoritative against that capture")
      mutations.foreach(value => SbtCompilerEvidence.decodeRetainedC(SbtCompilerEvidence.encode(value), native).isSuccess shouldBe false)
      SbtCompilerEvidence.decodeRetainedC(SbtCompilerEvidence.encode(evidence), native.copy(elapsedMillis = 2L)).isSuccess shouldBe false
    }

    "exclude a resolved module cache while guarding external sources, build inputs and declared resources" in _with_fixture { fixture =>
      Given("a captured failing module whose sources are outside its base and whose target also contains configured resources")
      val output = _external_layout(fixture)
      val descriptor = Files.writeString(Files.createDirectory(fixture.root.resolve(".bsp")).resolve("sbt.json"),
        "{ \"name\": \"sbt\" }")
      val prepared = _prepare(fixture, SbtOperation.TestCompile)
      val native = _process(prepared, Vector(output.configuration), Vector(_diagnostic(output.configuration)),
        layouts = Vector(output.event))
      When("the cache changes between preparation and assessment and the original invocation is retained")
      Files.writeString(output.cache, "new generated cache bytes")
      Files.writeString(output.cache.resolveSibling("new-entry"), "generated")
      Files.writeString(descriptor, "{\"name\":\"sbt\"}")
      val evidence = _assess(fixture, prepared, native)
      Then("the measured layout and unchanged inputs support a v10 receipt, including as-of readback")
      evidence.disposition shouldBe SbtCompilerEvidenceDisposition.Authoritative
      val scope = evidence.outputScope.get
      scope.outputDirectories shouldBe Vector("scala-lint-rules/consumer-input/target")
      scope.protectedDirectories shouldBe Vector("scala-lint-rules/consumer-input/target/custom-resources")
      val retained = SbtCompilerEvidence.encode(evidence)
      retained should include ("cncf.sbt-compiler-evidence.v10")
      SbtCompilerEvidence.decodeRetainedC(retained, native).toOption shouldBe Some(evidence)
      When("an actual external source changes after the capture")
      Files.writeString(output.source, "object Broken { val value: Int = 3 }")
      Then("the producer rejects the changed workspace and the historical read still describes the original event")
      _assess(fixture, prepared, native).disposition shouldBe SbtCompilerEvidenceDisposition.Stale
      SbtCompilerEvidence.decodeRetainedC(retained, native).toOption shouldBe Some(evidence)
      Vector(output.resource, fixture.root.resolve("build.sbt"), output.generationState).foreach { file =>
        Given("the workspace is freshly observed before an input outside the generated cache changes")
        val recaptured = _prepare(fixture, SbtOperation.TestCompile)
        val configuration = output.configuration.copy(sources = Vector(SbtCompilerCapture.fileIdentity(output.source)))
        val process = _process(recaptured, Vector(configuration), Vector(_diagnostic(configuration)),
          layouts = Vector(output.event))
        When("the input changes without another compiler observation")
        Files.writeString(file, "changed build input")
        Then("the new invocation is classified as stale")
        _assess(fixture, recaptured, process).disposition shouldBe SbtCompilerEvidenceDisposition.Stale
      }
    }

    "reject duplicate or crossed layout markers and modifications to the retained projection" in _with_fixture { fixture =>
      Given("one exact native layout record and one matching reporter error")
      val output = _external_layout(fixture)
      val prepared = _prepare(fixture, SbtOperation.Compile)
      val config = output.configuration
      def _native_(layouts: Vector[io.circe.Json]): ProcessExecutionResult =
        _process(prepared, Vector(config), Vector(_diagnostic(config)), layouts = layouts)
      val native = _native_(Vector(output.event))
      val evidence = _assess(fixture, prepared, native)
      val scope = evidence.outputScope.get
      When("the layout is duplicated, crossed with another target, or asserted differently in retained data")
      val crossed = io.circe.Json.arr(output.event.asArray.get.head.mapObject(
        _.add("project", io.circe.Json.fromString("unrelated-project"))))
      val duplicate = _native_(Vector(output.event, output.event))
      val crossedProcess = _native_(Vector(crossed))
      val mutations = Vector(evidence.copy(candidateDigest = "0" * 64),
        evidence.copy(outputScope = Some(scope.copy(preparationDigest = "0" * 64))),
        evidence.copy(outputScope = Some(scope.copy(outputDirectories = Vector("unproved/target")))),
        evidence.copy(outputScope = Some(scope.copy(preparationObservation = scope.preparationObservation + " "))))
      Then("none of those substitutions can confer authority")
      _assess(fixture, prepared, duplicate).disposition shouldBe SbtCompilerEvidenceDisposition.Invalid
      _assess(fixture, prepared, crossedProcess).disposition shouldBe SbtCompilerEvidenceDisposition.Invalid
      mutations.foreach(value =>
        SbtCompilerEvidence.decodeRetainedC(SbtCompilerEvidence.encode(value), native).isSuccess shouldBe false)
      SbtCompilerEvidence.decodeRetainedC(SbtCompilerEvidence.encode(evidence), native).toOption shouldBe Some(evidence)
    }

    "verify declared resource directories and exact targets without scheduling a build task" in _with_fixture { fixture =>
      Given("a scoped compiler receipt with a guarded resource directory under the module's target")
      val output = _external_layout(fixture)
      val prepared = _prepare(fixture, SbtOperation.Compile)
      val configuration = output.configuration
      val native = _process(prepared, Vector(configuration), Vector(_diagnostic(configuration)), layouts = Vector(output.event))
      val evidence = _assess(fixture, prepared, native)
      val directory = output.resource.getParent.toString
      val target = output.resource.getParent.getParent.toString
      When("the runtime prepares its independent query using the original admitted program")
      val audit = SbtCompilerResourceAudit.prepareExecutionC(evidence, fixture.execution).toOption.get
      Then("the query replaces the compiler task and keeps the original execution capability and limits")
      audit.request shouldBe fixture.execution.request
      audit.effectiveLimits shouldBe fixture.execution.effectiveLimits
      audit.definition.safeProgramIdentity shouldBe fixture.execution.definition.safeProgramIdentity
      audit.effectiveArguments.dropRight(2) shouldBe fixture.execution.effectiveArguments.dropRight(1)
      audit.effectiveArguments.last shouldBe "cncfAuditCompilerResources"
      val registration = audit.effectiveArguments(audit.effectiveArguments.size - 2)
      registration should include ("extracted.getOpt(ref / configuration / unmanagedResourceDirectories)")
      registration should include ("extracted.getOpt(ref / configuration / resourceDirectories)")
      registration should not include ("resourceGenerators")
      registration should include ("extracted.get(ref / target)")
      registration should not include ("runTask")
      registration should not include ("runAggregated")
      When("the driver returns a synthetic complete audit capture with the exact loaded target and guarded directory")
      val token = audit.definition._sbt_metadata.get.compilerResourceAudit.get
      def _marker_(status: String, targets: Vector[String], directories: Vector[String]): String = {
        val payload = io.circe.Json.obj("status" -> io.circe.Json.fromString(status),
          "targets" -> io.circe.Json.arr(targets.map(io.circe.Json.fromString)*),
          "resourceDirectories" -> io.circe.Json.arr(directories.map(io.circe.Json.fromString)*))
          .noSpaces.getBytes(StandardCharsets.UTF_8)
        "CNCF-COMPILER-RESOURCES-V1 " + token.nonce + " " + token.binding + " " +
          java.util.Base64.getUrlEncoder.withoutPadding.encodeToString(payload)
      }
      val marker = _marker_("accepted", Vector(target), Vector(directory))
      val observed = native.copy(termination = ProcessExecutionTermination.Exited(0), stdout = _capture(marker))
      Then("only a verified settings result with the exact target can authorize guarded directories")
      SbtCompilerResourceAudit.readC(evidence, audit, observed).toOption shouldBe Some(Vector(directory))
      val other = SbtCompilerResourceAudit.prepareExecutionC(evidence, fixture.execution).toOption.get
      SbtCompilerResourceAudit.readC(evidence, other, observed).isSuccess shouldBe false
      SbtCompilerResourceAudit.readC(evidence.copy(candidateDigest = "0" * 64), audit, observed).isSuccess shouldBe false
      val invalid = Vector(native, observed.copy(stdout = _capture(marker + "\n" + marker)),
        observed.copy(stdout = _capture(_marker_("accepted", Vector("relative-target"), Vector(directory)))),
        observed.copy(stdout = _capture(_marker_("accepted", Vector(target + "/nested"), Vector(directory)))),
        observed.copy(stdout = _capture(_marker_("unprotected", Vector.empty, Vector.empty))),
        observed.copy(stdout = observed.stdout.copy(truncated = true)),
        observed.copy(stderr = _capture(marker)), observed.copy(safeProgramIdentity = "another-program"))
      invalid.foreach(result => SbtCompilerResourceAudit.readC(evidence, audit, result).isSuccess shouldBe false)
    }

    "retain a reformatted BSP descriptor in an unscoped compiler receipt and reject a dropped declared scope" in _with_fixture { fixture =>
      val output = _external_layout(fixture)
      val bsp = Files.createDirectory(fixture.root.resolve(".bsp"))
      val descriptor = Files.writeString(bsp.resolve("sbt.json"), "{ \"name\": \"sbt\" }")
      val layout = io.circe.Json.fromValues(output.event.asArray.get.map(_.mapObject(_.add(
        "target", io.circe.Json.fromString(fixture.root.resolve("custom-output").toString)))))
      val prepared = _prepare(fixture, SbtOperation.Compile)
      val diagnostic = _diagnostic(output.configuration)
      val native = _process(prepared, Vector(output.configuration), Vector(diagnostic), layouts = Vector(layout))
      Files.writeString(descriptor, "{\"name\":\"sbt\"}")
      val evidence = _assess(fixture, prepared, native)
      evidence.disposition shouldBe SbtCompilerEvidenceDisposition.Authoritative
      evidence.outputScope shouldBe None
      SbtCompilerEvidence.decodeRetainedC(SbtCompilerEvidence.encode(evidence), native).toOption shouldBe Some(evidence)

      val resource = Files.createDirectory(bsp.resolve("resources"))
      val withResource = io.circe.Json.fromValues(layout.asArray.get.map(_.mapObject(_.add(
        "protectedDirectories", io.circe.Json.arr(io.circe.Json.fromString(resource.toString))))))
      val protectedCapture = _prepare(fixture, SbtOperation.Compile)
      val protectedProcess = _process(protectedCapture, Vector(output.configuration), Vector(diagnostic),
        layouts = Vector(withResource))
      val scoped = _assess(fixture, protectedCapture, protectedProcess)
      scoped.outputScope.get.protectedDirectories shouldBe Vector(".bsp/resources")
      val observation = protectedCapture.definition._sbt_metadata.get.compilerCapture.get.observation.get
      val forged = scoped.copy(outputScope = None,
        candidateDigest = ScalaToolWorkspaceSnapshot.compilerUnscopedObservation(observation).digest)
      SbtCompilerEvidence.decodeRetainedC(SbtCompilerEvidence.encode(forged), protectedProcess).isSuccess shouldBe false
    }

    "retain an authoritative v9 compiler failure when only the optional output layout is unavailable" in _with_fixture { fixture =>
      Given("an unchanged workspace with complete compiler inputs and an unavailable output layout")
      val prepared = _prepare(fixture, SbtOperation.TestCompile)
      val configuration = _configuration(fixture)
      val diagnostic = _diagnostic(configuration)
      val layoutunavailable = _unavailable_value("output-layout")
      val native = _process(prepared, Vector(configuration), Vector(diagnostic),
        layoutunavailable = Vector(layoutunavailable))
      When("the same native capture is assessed and read again from the saved compiler receipt")
      val evidence = _assess(fixture, prepared, native)
      val retained = SbtCompilerEvidence.encode(evidence)
      Then("the v9 receipt retains the exact failed compiler observation without an output scope")
      evidence.disposition shouldBe SbtCompilerEvidenceDisposition.Authoritative
      evidence.outputScope shouldBe None
      evidence.configurations shouldBe Vector(configuration)
      evidence.diagnostics shouldBe Vector(diagnostic)
      retained should include ("cncf.sbt-compiler-evidence.v9")
      SbtCompilerEvidence.decodeRetainedC(retained, native).toOption shouldBe Some(evidence)
      When("a diagnostic-source failure is also present in the observed compiler output")
      val incomplete = _process(prepared, Vector(configuration), Vector(diagnostic), unavailable = true,
        unavailablevalue = _unavailable_value("diagnostic-source"), layoutunavailable = Vector(layoutunavailable))
      val failed = _assess(fixture, prepared, incomplete)
      Then("incomplete compiler input evidence still prevents agreement")
      failed.disposition shouldBe SbtCompilerEvidenceDisposition.Missing
      failed.reason shouldBe "compiler-input-capture-unavailable-diagnostic-source"
      val forged = failed.copy(disposition = SbtCompilerEvidenceDisposition.Authoritative, reason = evidence.reason)
      SbtCompilerEvidence.decodeRetainedC(SbtCompilerEvidence.encode(forged), incomplete).isSuccess shouldBe false
    }

    "reject malformed and conflicting observations of optional output-layout unavailability" in _with_fixture { fixture =>
      Given("a complete reporter observation and the one valid optional unavailable marker")
      val output = _external_layout(fixture)
      val prepared = _prepare(fixture, SbtOperation.Compile)
      val configs = Vector(output.configuration)
      val errors = configs.map(_diagnostic)
      val marker = _unavailable_value("output-layout")
      val reference = _assess(fixture, prepared, _process(prepared, configs, errors, layoutunavailable = Vector(marker)))
      When("the marker is malformed, duplicated, placed after the compiler events, or accompanied by a layout")
      val malformed = marker.mapObject(_.add("unexpected", io.circe.Json.True))
      val captures = Vector(
        _process(prepared, configs, errors, layoutunavailable = Vector(malformed)),
        _process(prepared, configs, errors, layoutunavailable = Vector(marker, marker)),
        _process(prepared, configs, errors, unavailable = true, unavailablevalue = marker),
        _process(prepared, configs, errors, layouts = Vector(output.event), layoutunavailable = Vector(marker)))
      Then("neither initial assessment nor retained readback accepts those observations as authoritative")
      captures.foreach { capture =>
        _assess(fixture, prepared, capture).disposition shouldBe SbtCompilerEvidenceDisposition.Invalid
        val forged = reference.copy(processDigest = SbtCompilerCapture.processDigest(capture))
        SbtCompilerEvidence.decodeRetainedC(SbtCompilerEvidence.encode(forged), capture).isSuccess shouldBe false
      }
    }

    "reject a completed failing target followed by an orphan compiler input" in _with_fixture { fixture =>
      Given("a complete failing reporter group followed by another target whose error callback stops after emitting inputs")
      val prepared = _prepare(fixture, SbtOperation.Compile)
      val first = _configuration(fixture)
      val second = first.copy(identity = "orphan-input", projectId = "other-module", sourceSet = "test")
      val complete = _process(prepared, Vector(first), Vector(_diagnostic(first)))
      val evidence = _assess(fixture, prepared, complete)
      val orphan = _process(prepared, Vector(second), Vector.empty)
      val marker = new String(orphan.stdout.content.toArray, StandardCharsets.UTF_8).linesIterator.next()
      val interrupted = complete.copy(stdout = _capture(
        new String(complete.stdout.content.toArray, StandardCharsets.UTF_8) + "\n" + marker))
      When("the complete native byte capture is assessed and an authoritative sidecar claims only the completed target")
      val incomplete = _assess(fixture, prepared, interrupted)
      val claimed = evidence.copy(processDigest = SbtCompilerCapture.processDigest(interrupted))
      Then("the orphan is retained as invalid evidence and a matching native digest cannot establish agreement")
      incomplete.disposition shouldBe SbtCompilerEvidenceDisposition.Invalid
      incomplete.reason shouldBe "incomplete-compiler-event-group"
      incomplete.configurations shouldBe Vector(first, second)
      incomplete.diagnostics shouldBe evidence.diagnostics
      claimed.processDigest shouldBe SbtCompilerCapture.processDigest(interrupted)
      SbtCompilerEvidence.decodeRetainedC(SbtCompilerEvidence.encode(claimed), interrupted).isSuccess shouldBe false
    }

    "reject an orphan-only compiler input without treating it as missing capture" in _with_fixture { fixture =>
      Given("an emitted compiler input whose corresponding error was never captured")
      val prepared = _prepare(fixture, SbtOperation.Compile)
      val configuration = _configuration(fixture)
      val complete = _process(prepared, Vector(configuration), Vector(_diagnostic(configuration)))
      val evidence = _assess(fixture, prepared, complete)
      val orphan = _process(prepared, Vector(configuration), Vector.empty)
      When("the orphan-only failed invocation is assessed or paired with a claimed authoritative sidecar")
      val incomplete = _assess(fixture, prepared, orphan)
      val claimed = evidence.copy(processDigest = SbtCompilerCapture.processDigest(orphan))
      Then("the incomplete group cannot supply authoritative agreement on either path")
      incomplete.disposition shouldBe SbtCompilerEvidenceDisposition.Invalid
      incomplete.reason shouldBe "incomplete-compiler-event-group"
      incomplete.configurations shouldBe Vector(configuration)
      incomplete.diagnostics shouldBe empty
      claimed.processDigest shouldBe SbtCompilerCapture.processDigest(orphan)
      SbtCompilerEvidence.decodeRetainedC(SbtCompilerEvidence.encode(claimed), orphan).isSuccess shouldBe false
    }

    "preserve independently repeated diagnostic events in a complete compiler group" in _with_fixture { fixture =>
      Given("one exact compiler configuration and two equal-valued reporter error events")
      val prepared = _prepare(fixture, SbtOperation.Compile)
      val configuration = _configuration(fixture)
      val errors = Vector.fill(2)(_diagnostic(configuration))
      val native = _process(prepared, Vector(configuration), errors)
      When("the complete group is assessed and retained")
      val evidence = _assess(fixture, prepared, native)
      Then("both independent events remain in order without invalidating the complete group")
      evidence.disposition shouldBe SbtCompilerEvidenceDisposition.Authoritative
      evidence.diagnostics shouldBe errors
      SbtCompilerEvidence.decodeRetainedC(SbtCompilerEvidence.encode(evidence), native).toOption shouldBe Some(evidence)
    }

    "keep a silent unavailable sibling separate from an actual error with unavailable inputs" in _with_fixture { fixture =>
      Given("one complete failing scope and a sibling whose pre-compiler snapshot is unavailable but reports no error")
      val prepared = _prepare(fixture, SbtOperation.Compile)
      val configuration = _configuration(fixture)
      val native = _process(prepared, Vector(configuration), Vector(_diagnostic(configuration)))
      When("only the failing reporter emits its saved inputs and error")
      val evidence = _assess(fixture, prepared, native)
      Then("the silent sibling does not veto exact attribution or retained readback")
      evidence.disposition shouldBe SbtCompilerEvidenceDisposition.Authoritative
      evidence.configurations shouldBe Vector(configuration)
      SbtCompilerEvidence.decodeRetainedC(SbtCompilerEvidence.encode(evidence), native).toOption shouldBe Some(evidence)
      When("the unavailable sibling actually reports an error and emits the failed-closed marker")
      val unavailable = _process(prepared, Vector(configuration), Vector(_diagnostic(configuration)), unavailable = true)
      val incomplete = _assess(fixture, prepared, unavailable)
      Then("the known error remains visible but the unknown failing configuration prevents agreement")
      incomplete.disposition shouldBe SbtCompilerEvidenceDisposition.Missing
      incomplete.reason shouldBe "compiler-input-capture-unavailable"
      incomplete.diagnostics shouldBe evidence.diagnostics
      incomplete.configurations shouldBe evidence.configurations
      SbtCompilerEvidence.decodeRetainedC(SbtCompilerEvidence.encode(incomplete.copy(
        disposition = SbtCompilerEvidenceDisposition.Authoritative, reason = evidence.reason)), unavailable).isSuccess shouldBe false
    }

    "keep absent, crossed, duplicate, malformed and truncated observations unverified" in _with_fixture { fixture =>
      Given("a prepared invocation and its exact synthetic compiler/source identity")
      val prepared = _prepare(fixture, SbtOperation.Compile)
      val configuration = _configuration(fixture)
      val error = _diagnostic(configuration)
      val complete = _process(prepared, Vector(configuration), Vector(error))
      When("capture is missing or cannot be matched to unique actual inputs")
      val absent = complete.copy(stdout = ProcessExecutionCapture(Vector.empty, 0L, false))
      val crossed = _process(prepared, Vector(configuration), Vector(error.copy(configuration = "other-target")))
      val duplicate = _process(prepared, Vector(configuration, configuration), Vector(error))
      val malformed = complete.copy(stdout = _capture("CNCF-COMPILER-V1 malformed\n"))
      val truncated = complete.copy(stdout = complete.stdout.copy(truncated = true))
      Then("no process success or console task name supplies the missing attribution")
      _assess(fixture, prepared, absent).disposition shouldBe SbtCompilerEvidenceDisposition.Missing
      Vector(crossed, duplicate, malformed, truncated).foreach(value =>
        _assess(fixture, prepared, value).disposition shouldBe SbtCompilerEvidenceDisposition.Invalid)
      val historical = SbtExecutionResult(SbtTarget(fixture.id), SbtOperation.Compile, complete)
      historical.compilerEvidence shouldBe None
      historical.outcome shouldBe SbtExecutionOutcome.Failed(1)
    }

    "retain independent failing targets as ambiguous rather than choose one by source directory" in _with_fixture { fixture =>
      Given("a shared source reported as an error by two distinct compiler targets")
      val prepared = _prepare(fixture, SbtOperation.Compile)
      val first = _configuration(fixture)
      val second = first.copy(identity = "test-input", projectId = "other-module", sourceSet = "test")
      When("both same-invocation reporter records are captured")
      val evidence = _assess(fixture, prepared, _process(prepared, Vector(first, second), Vector(_diagnostic(first), _diagnostic(second))))
      Then("both targets and both diagnostics survive and selection remains unresolved")
      evidence.disposition shouldBe SbtCompilerEvidenceDisposition.Ambiguous
      evidence.configurations shouldBe Vector(first, second)
      evidence.diagnostics.size shouldBe 2
    }

    "reject changed source or build inputs and changed compiler classpath identities" in _with_fixture { fixture =>
      Given("the exact pre-invocation inventory and synthetic reporter inputs")
      val prepared = _prepare(fixture, SbtOperation.Compile)
      val configuration = _configuration(fixture)
      val native = _process(prepared, Vector(configuration), Vector(_diagnostic(configuration)))
      When("build inputs change before typed result decoding")
      Files.writeString(fixture.root.resolve("build.sbt"), "scalaVersion := \"changed\"")
      Then("the actual failure stays retained while attribution becomes stale")
      _assess(fixture, prepared, native).disposition shouldBe SbtCompilerEvidenceDisposition.Stale
      Files.writeString(fixture.root.resolve("build.sbt"), "scalaVersion := \"3.3.8\"")
      Files.writeString(fixture.source, "object Changed")
      _assess(fixture, prepared, native).disposition shouldBe SbtCompilerEvidenceDisposition.Stale
      Files.writeString(fixture.source, "object Broken { val value: Int = \"wrong\" }")
      Files.writeString(fixture.classpath, "changed compiler dependency")
      _assess(fixture, prepared, native).disposition shouldBe SbtCompilerEvidenceDisposition.Stale
    }

    "retain a cold compiler output's absent identity without creating it or accepting unrelated drift" in _with_fixture { fixture =>
      Given("an exact failed compiler whose ordered classpath includes its not-yet-created output")
      val prepared = _prepare(fixture, SbtOperation.TestCompile)
      val initial = _configuration(fixture)
      val output = Paths.get(initial.classesDirectory)
      val absent = SbtCompilerCapture.classpathIdentity(output)
      val unrelated = fixture.root.resolve("target/unrelated-classes")
      val other = SbtCompilerCapture.classpathIdentity(unrelated)
      val configuration = initial.copy(sourceSet = "test", classpath = absent +: initial.classpath :+ other)
      val native = _process(prepared, Vector(configuration), Vector(_diagnostic(configuration)))
      When("read-only input capture records absence and Zinc subsequently creates only an empty own output")
      Files.exists(output.getParent) shouldBe false
      absent.sha256 shouldBe SbtCompilerCapture.absentClasspathSha256
      absent.sha256 should not be ScalaToolWorkspaceSnapshot.sha256(Vector.empty)
      _assess(fixture, prepared, native).disposition shouldBe SbtCompilerEvidenceDisposition.Authoritative
      Files.createDirectories(output)
      val evidence = _assess(fixture, prepared, native)
      Then("the original absent identity and every ordered entry survive exact native retention")
      evidence.disposition shouldBe SbtCompilerEvidenceDisposition.Authoritative
      evidence.configurations.head.classpath shouldBe configuration.classpath
      SbtCompilerEvidence.decodeRetainedC(SbtCompilerEvidence.encode(evidence), native).toOption shouldBe Some(evidence)
      When("a different absent entry becomes empty or the own output obtains content")
      Files.createDirectory(unrelated)
      Then("neither change is attributed to the compiler-owned empty-output transition")
      _assess(fixture, prepared, native).disposition shouldBe SbtCompilerEvidenceDisposition.Stale
      Files.delete(unrelated)
      val unexpected = Files.createDirectory(output.resolve("unexpected-directory"))
      _assess(fixture, prepared, native).disposition shouldBe SbtCompilerEvidenceDisposition.Stale
      Files.delete(unexpected)
      val produced = Files.writeString(output.resolve("Unexpected.class"), "different compiler input")
      _assess(fixture, prepared, native).disposition shouldBe SbtCompilerEvidenceDisposition.Stale
      Files.delete(produced)
      Files.delete(output)
      Files.createSymbolicLink(output, fixture.root)
      _assess(fixture, prepared, native).disposition should not be SbtCompilerEvidenceDisposition.Authoritative
      intercept[java.nio.file.NoSuchFileException] {
        SbtCompilerCapture.fileIdentity(fixture.root.resolve("missing-source.scala"))
      }
    }

    "retain bounded unavailable stages while rejecting arbitrary stage observations" in _with_fixture { fixture =>
      Given("the same original failed process with a failed-closed capture observation")
      val prepared = _prepare(fixture, SbtOperation.TestCompile)
      val value = io.circe.Json.obj("stage" -> io.circe.Json.fromString("classpath"),
        "reason" -> io.circe.Json.fromString("capture-unavailable"))
      When("the observer identifies its finite capture stage without exception text or paths")
      val native = _process(prepared, Vector.empty, Vector.empty, unavailable = true, unavailablevalue = value)
      val evidence = _assess(fixture, prepared, native)
      Then("the stage survives as missing evidence rather than compiler agreement")
      evidence.disposition shouldBe SbtCompilerEvidenceDisposition.Missing
      evidence.reason shouldBe "compiler-input-capture-unavailable-classpath"
      SbtCompilerEvidence.decodeRetainedC(SbtCompilerEvidence.encode(evidence), native).toOption shouldBe Some(evidence)
      val invalid = _process(prepared, Vector.empty, Vector.empty, unavailable = true,
        unavailablevalue = value.deepMerge(io.circe.Json.obj("stage" -> io.circe.Json.fromString("arbitrary"))))
      _assess(fixture, prepared, invalid).disposition shouldBe SbtCompilerEvidenceDisposition.Invalid
    }

    "reject observations from another physical checkout and unavailable classpath entries" in _with_fixture { fixture =>
      Given("two independent physical workspaces and an observed compiler configuration")
      _with_fixture { other =>
        val prepared = _prepare(fixture, SbtOperation.Compile)
        val configuration = _configuration(other)
        When("another checkout's source records are crossed into this invocation")
        val evidence = _assess(fixture, prepared, _process(prepared, Vector(configuration), Vector(_diagnostic(configuration))))
        Then("equal logical names cannot authorize crossed compiler evidence")
        evidence.disposition shouldBe SbtCompilerEvidenceDisposition.Invalid
        val own = _configuration(fixture)
        val native = _process(prepared, Vector(own), Vector(_diagnostic(own)))
        Files.delete(fixture.classpath)
        _assess(fixture, prepared, native).disposition should not be SbtCompilerEvidenceDisposition.Authoritative
      }
    }
  }

  private def _with_fixture(f: Fixture => Unit): Unit = {
    val root = Files.createTempDirectory(Files.createDirectories(Paths.get("target", "sbt-compiler-evidence-spec").toAbsolutePath), "case-")
    val dependency = Files.createTempFile(root.getParent, "compiler-dependency-", ".jar")
    try {
      Files.writeString(root.resolve("build.sbt"), "scalaVersion := \"3.3.8\"")
      val source = Files.writeString(root.resolve("Broken.scala"), "object Broken { val value: Int = \"wrong\" }")
      Files.writeString(dependency, "synthetic compiler dependency")
      val id = WorkspaceId.parseC("compiler-project").toOption.get
      val binding = WorkspaceBinding.createC(id, root).toOption.get
      val limits = ProcessExecutionLimits(Some(1000), Some(1000), Some(100), Some(1048576), Some(1048576),
        Some(1048576), Some(16), Some(1048576), Some(16), Some(1048576), Some(1048576))
      val capability = ProcessCapabilityId.parseC("compiler-project-compile").toOption.get
      val definition = SbtProgramDefinition.createC(binding, SbtOperation.Compile, capability, "compiler-project-compile",
        Paths.get("/bin/sh"), limits, Map.empty).toOption.get
      f(Fixture(root.toRealPath(), source.toRealPath(), dependency.toRealPath(), id,
        ResolvedProcessExecution(ProcessExecutionRequest(capability), definition, limits)))
    } finally {
      val walk = Files.walk(root)
      try walk.iterator.asScala.toVector.sortBy(_.getNameCount).reverse.foreach(Files.delete(_)) finally walk.close()
      Files.deleteIfExists(dependency)
    }
  }
  private def _prepare(fixture: Fixture, operation: SbtOperation): ResolvedProcessExecution = {
    val original = fixture.execution
    val metadata = original.definition._sbt_metadata.get.copy(operation = operation)
    val definition = ProcessProgramDefinition.fromSbtRuntimeC(original.definition.capability, original.definition.safeProgramIdentity,
      original.definition._executable_location, original.definition.fixedArguments.dropRight(1) :+
        (if (operation == SbtOperation.Compile) "compile" else "Test / compile"), original.effectiveLimits, Map.empty, metadata).toOption.get
    SbtCompilerCapture.prepareC(original.copy(definition = definition), true).toOption.get
  }
  private def _configuration(fixture: Fixture): SbtCompilerConfiguration = SbtCompilerConfiguration("main-input",
    fixture.root.toUri.toString, "module", fixture.root.toString, "main", "3.3.8", Vector("-deprecation", "-Werror"),
    Vector(SbtCompilerCapture.fileIdentity(fixture.classpath)), Vector(SbtCompilerCapture.fileIdentity(fixture.source)),
    fixture.root.resolve("target/classes").toString)
  private def _diagnostic(configuration: SbtCompilerConfiguration): SbtCompilerDiagnostic =
    SbtCompilerDiagnostic(configuration.identity, configuration.sources.head, Some(1), "type mismatch")

  private final case class ExternalLayout(configuration: SbtCompilerConfiguration, event: io.circe.Json,
    source: Path, resource: Path, cache: Path, generationState: Path)

  private def _external_layout(fixture: Fixture): ExternalLayout = {
    val index = Files.createDirectory(fixture.root.resolve(".git")).resolve("index")
    val header = java.nio.ByteBuffer.allocate(12).putInt(0x44495243).putInt(2).putInt(0).array()
    Files.write(index, header ++ java.security.MessageDigest.getInstance("SHA-1").digest(header))
    Files.writeString(fixture.root.resolve("build.sbt"),
      """lazy val consumerInput = project.in(file("scala-lint-rules/consumer-input"))
        |  .settings(Compile / unmanagedSourceDirectories := Seq((ThisBuild / baseDirectory).value / "fixtures"))
        |""".stripMargin)
    val module = Files.createDirectories(fixture.root.resolve("scala-lint-rules/consumer-input"))
    val target = Files.createDirectories(module.resolve("target"))
    val sourcedirectory = Files.createDirectories(fixture.root.resolve("fixtures"))
    val source = Files.writeString(sourcedirectory.resolve("Broken.scala"), "object Broken { val value: Int = \"wrong\" }")
    val resources = Files.createDirectories(target.resolve("custom-resources"))
    val resource = Files.writeString(resources.resolve("file.json"), "before")
    val cache = Files.writeString(Files.createDirectories(target.resolve("scala-3.3.8/update/update_cache_3"))
      .resolve("inputs"), "original cache")
    val generationState = Files.writeString(Files.createDirectories(fixture.root.resolve("target/sbt-cozy"))
      .resolve("generation-state.properties"), "original state")
    val configuration = _configuration(fixture).copy(projectId = "consumerInput", moduleRoot = module.toString,
      sources = Vector(SbtCompilerCapture.fileIdentity(source)), classesDirectory = target.resolve("scala-3.3.8/classes").toString)
    def _string_(s: String): io.circe.Json = io.circe.Json.fromString(s)
    val event = io.circe.Json.arr(io.circe.Json.obj("build" -> _string_(configuration.buildUri),
      "project" -> _string_(configuration.projectId), "base" -> _string_(configuration.moduleRoot),
      "target" -> _string_(target.toString),
      "protectedDirectories" -> io.circe.Json.arr(_string_(sourcedirectory.toString), _string_(resources.toString))))
    ExternalLayout(configuration, event, source, resource, cache, generationState)
  }

  private def _capture(value: String): ProcessExecutionCapture = {
    val bytes = value.getBytes(StandardCharsets.UTF_8).toVector
    ProcessExecutionCapture(bytes, bytes.size.toLong, false)
  }
  private def _unavailable_value(stage: String): io.circe.Json = io.circe.Json.obj(
    "stage" -> io.circe.Json.fromString(stage), "reason" -> io.circe.Json.fromString("capture-unavailable"))

  private def _process(prepared: ResolvedProcessExecution, inputs: Vector[SbtCompilerConfiguration], errors: Vector[SbtCompilerDiagnostic],
    unavailable: Boolean = false, unavailablevalue: io.circe.Json = io.circe.Json.Null,
    layouts: Vector[io.circe.Json] = Vector.empty, layoutunavailable: Vector[io.circe.Json] = Vector.empty,
    managed: Option[String] = None): ProcessExecutionResult = {
    val metadata = prepared.definition._sbt_metadata.get
    val capture = metadata.compilerCapture.get
    def _marker_(kind: String, value: io.circe.Json): String = {
      val json = io.circe.Json.obj("kind" -> io.circe.Json.fromString(kind), "value" -> value,
        "binding" -> io.circe.Json.fromString(SbtCompilerCapture.captureBindingToken(metadata.binding.workspaceId.print,
          capture, metadata.operation)))
      "CNCF-COMPILER-V1 " + capture.invocation + " " + java.util.Base64.getUrlEncoder.withoutPadding
        .encodeToString(json.noSpaces.getBytes(StandardCharsets.UTF_8))
    }
    val stdout = (layoutunavailable.map(_marker_("unavailable", _)) ++ layouts.map(_marker_("layout", _)) ++
      inputs.map { c =>
        val configuration = SbtCompilerEvidence.configurationJson(c)
        _marker_("inputs", configuration.mapObject(obj => managed.fold(obj)(encoded =>
          obj.add("managedFiles", io.circe.Json.fromString(encoded)))))
      } ++
      errors.map(d => _marker_("error", SbtCompilerEvidence.diagnosticJson(d))) ++
      (if (unavailable) Vector(_marker_("unavailable", unavailablevalue)) else Vector.empty) :+ "[error] Compilation failed").mkString("\n")
    ProcessExecutionResult(ProcessExecutionTermination.Exited(1), _capture(stdout), _capture(""), Vector.empty, 1L, "compiler-project-compile")
  }
  private def _assess(fixture: Fixture, prepared: ResolvedProcessExecution, process: ProcessExecutionResult): SbtCompilerEvidence =
    SbtCompilerCapture.assess(SbtTarget(fixture.id, compilerEvidenceRequested = true), prepared.definition._sbt_metadata.get.operation, prepared, process)
}
object SbtCompilerEvidenceSpec {
  final case class Fixture(root: Path, source: Path, classpath: Path, id: WorkspaceId, execution: ResolvedProcessExecution)
}
