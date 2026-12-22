import java.io.{BufferedOutputStream, DataOutputStream}
import java.nio.file.{Files, Path, Paths, StandardOpenOption}
import sbt._
import sbt.testing.TestSelector

/** Captures sbt's event stream in the build JVM, including events relayed from forked tests. */
object AdmissionEventReport {
  val output: Option[Path] = sys.props.get("cncf.sbt.admission.events").map(Paths.get(_))

  final class Collector extends TestReportListener {
    private var _active = false
    private var _events = Vector.empty[(String, String, String)]
    private var _invalid = false

    def begin(): Unit = synchronized {
      require(!_active, "An Admission event collection is already active")
      _events = Vector.empty
      _invalid = false
      _active = true
    }

    def reset(): Unit = synchronized {
      _active = false
      _events = Vector.empty
      _invalid = false
    }

    def startGroup(name: String): Unit = ()
    def endGroup(name: String, failure: Throwable): Unit = synchronized {
      if (_active) _invalid = true
    }
    def endGroup(name: String, result: sbt.protocol.testing.TestResult): Unit = synchronized {
      if (_active && result != sbt.protocol.testing.TestResult.Passed) _invalid = true
    }

    def testEvent(event: TestEvent): Unit = synchronized {
      if (_active) event.detail.foreach { detail =>
        detail.selector() match {
          case test: TestSelector if _events.size < 4096 =>
            _events :+= ((detail.fullyQualifiedName(), test.testName(), detail.status().name()))
          case _ => _invalid = true
        }
      }
    }

    def complete(path: Path, selected: Vector[(String, String)]): Unit = synchronized {
      require(_active && selected.nonEmpty && selected.size <= 4096, "Invalid Admission event collection")
      val stream = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(path, StandardOpenOption.CREATE_NEW)))
      try {
        stream.writeUTF("cncf.sbt.admission.events.v2")
        stream.writeUTF(path.getFileName.toString)
        stream.writeInt(selected.size)
        selected.foreach { case (suite, test) =>
          stream.writeUTF(suite)
          stream.writeUTF(test)
        }
        stream.writeInt(_events.size)
        _events.foreach { case (suite, test, status) =>
          stream.writeUTF(suite)
          stream.writeUTF(test)
          stream.writeUTF(status)
        }
        stream.writeBoolean(!_invalid)
      } finally stream.close()
    }
  }
}
