package org.goldenport.cncf.component.cache

import java.nio.file.{Files, Path}
import java.util.stream.Stream
import scala.jdk.CollectionConverters.*

/** Incremental explicit-operation traversal; acquisitions never construct it.
  * A cursor retains native directory iteration, avoiding rescans of a large prefix.
  * @since   Oct. 22, 2026
  * @version Nov. 30, 2026
  */
private[cache] final class ManagedCacheInventory(root: Path, files: ManagedCacheFiles) extends AutoCloseable {
  import ManagedCacheInventory.*

  private val _walks = (ArchiveKind.values.toVector.flatMap { kind => Vector(
    ("extracted", root.resolve("extracted").resolve(kind.directory), Some(kind)),
    ("source", root.resolve("sources").resolve(kind.directory), Some(kind)),
    ("coordinate", root.resolve(kind.directory), Some(kind)))
  } :+ (("staging", root.resolve("staging"), None))).flatMap { case (pool, base, kind) =>
    if (Files.isDirectory(base)) {
      val depth = pool match {
        case "source" => 1
        case "extracted" => 2
        case "staging" => 3
        case _ => Int.MaxValue
      }
      val stream = Files.walk(base, depth)
      Some(new Walk(pool, base, kind, stream, stream.iterator().asScala))
    } else None
  }
  private var _position = 0

  def hasMore: Boolean = _walks.exists(_.hasMore)

  def nextBatch(maxVisits: Int): Batch = {
    val entries = Vector.newBuilder[Entry]
    var visited = 0
    while (visited < maxVisits && hasMore) {
      val walk = _walks(_position % _walks.size)
      _position = (_position + 1) % _walks.size
      if (walk.hasMore) {
        val path = walk.paths.next()
        visited += 1
        files.visited(path)
        val relative = walk.base.relativize(path)
        val count = if (path == walk.base) 0 else relative.getNameCount
        val directory = Files.isDirectory(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)
        val kind = walk.kind
        if (walk.pool == "source" && count == 1 && directory && path.getFileName.toString.matches("[0-9a-f]{64}")) {
          val source = SourceGeneration(kind.get, path.getFileName.toString)
          entries += Entry("source", source.key, path, Some(source))
        } else if (walk.pool == "extracted" && count == 2 && directory &&
            relative.getName(0).toString.matches("[0-9a-f]{64}") && path.getFileName.toString == kind.get.profile) {
          val source = SourceGeneration(kind.get, relative.getName(0).toString)
          entries += Entry("extracted", ExtractionGeneration(source).key, path, Some(source))
        } else if (walk.pool == "staging" && count == 3 && directory &&
            relative.getName(0).toString.matches("[0-9]{4}") && relative.getName(1).toString.matches("[0-9]{2}") &&
            path.getFileName.toString.matches("[0-9a-f-]{36}")) {
          entries += Entry("staging", path.getFileName.toString, path, None)
        } else if (walk.pool == "coordinate" && !directory &&
            Files.isRegularFile(path, java.nio.file.LinkOption.NOFOLLOW_LINKS) && path.getFileName.toString.endsWith(kind.get.suffix)) {
          entries += Entry("coordinate", path.toAbsolutePath.normalize.toString, path, None)
        }
      }
    }
    Batch(entries.result(), hasMore, visited)
  }

  def close(): Unit = _walks.foreach(_.close())
}

private[cache] object ManagedCacheInventory {
  final case class Entry(pool: String, key: String, directory: Path, source: Option[SourceGeneration])
  final case class Batch(entries: Vector[Entry], truncated: Boolean, visited: Int)

  private final class Walk(val pool: String, val base: Path, val kind: Option[ArchiveKind],
    stream: Stream[Path], val paths: Iterator[Path]) extends AutoCloseable {
    private var _closed = false
    def hasMore: Boolean = {
      if (_closed) false
      else if (paths.hasNext) true
      else { close(); false }
    }
    def close(): Unit = if (!_closed) { _closed = true; stream.close() }
  }
}

/** A per-selection durable FIFO, not a cache inventory. Each constant-sized
  * node is addressed directly; reopening never lists or materializes a backlog.
  * State replacement advances head and tail together. One interrupted append
  * can leave a node at tail; that exact node is recovered before further work.
  */
private[cache] final class ManagedCarRetirementQueue(root: Path, policy: ManagedCachePolicy, files: ManagedCacheFiles) {
  import ManagedCarRetirementQueue.*
  import io.circe.Json

  private def _base(key: String): Path = {
    require(key.matches("[0-9a-f]{64}"), "invalid local CAR selection key")
    root.resolve("metadata/car-retirements").resolve(key)
  }
  private def _node(base: Path, position: Long): Path = base.resolve("nodes").resolve(f"$position%020d.json")
  private def _read(path: Path): io.circe.HCursor = {
    require(Files.isRegularFile(path, java.nio.file.LinkOption.NOFOLLOW_LINKS) && Files.size(path) <= 65536L,
      "invalid retirement queue record")
    io.circe.parser.parse(Files.readString(path)).fold(throw _, identity).hcursor
  }
  private def _source(base: Path, position: Long): SourceGeneration = {
    val cursor = _read(_node(base, position))
    require(cursor.get[String]("schema").contains("cncf.car-retirement-node.v1") &&
      cursor.get[String]("selection").contains(base.getFileName.toString) && cursor.get[Long]("position").contains(position),
      "invalid retirement node linkage")
    SourceGeneration(ArchiveKind.Car, cursor.get[String]("digest").fold(throw _, identity))
  }
  private def _write(path: Path, value: Json): Unit = ManagedCacheFiles.atomicJson(files, path, value)
  private def _save(base: Path, state: State): Unit = _write(base.resolve("state.json"), Json.obj(
    "schema" -> Json.fromString("cncf.car-retirement-queue.v1"),
    "head" -> Json.fromLong(state.head), "tail" -> Json.fromLong(state.tail)))
  private def _state(base: Path): State = {
    val path = base.resolve("state.json")
    val state = if (!Files.exists(path)) State(0L, 0L) else {
      val cursor = _read(path)
      require(cursor.get[String]("schema").contains("cncf.car-retirement-queue.v1"), "invalid retirement queue schema")
      State(cursor.get[Long]("head").fold(throw _, identity), cursor.get[Long]("tail").fold(throw _, identity))
    }
    require(state.head >= 0L && state.tail >= state.head && state.tail < Long.MaxValue,
      "invalid retirement queue positions")
    // Only this direct address can be an append interrupted before state rename.
    if (Files.exists(_node(base, state.tail))) {
      _source(base, state.tail)
      val recovered = state.copy(tail = state.tail + 1L)
      _save(base, recovered)
      recovered
    } else state
  }
  private def _append(base: Path, tail: Long, source: SourceGeneration): Unit = {
    require(source.kind == ArchiveKind.Car && tail < Long.MaxValue - 1L, "invalid CAR retirement append")
    _write(_node(base, tail), Json.obj("schema" -> Json.fromString("cncf.car-retirement-node.v1"),
      "selection" -> Json.fromString(base.getFileName.toString), "position" -> Json.fromLong(tail),
      "digest" -> Json.fromString(source.digest)))
  }
  private def _lock(key: String): Path = root.resolve("locks/car-retirements").resolve(key + ".lock")

  /** Called before removing the protecting pointer. Failure leaves it current. */
  def enqueue(key: String, source: SourceGeneration): Unit = {
    val base = _base(key)
    val pin = ManagedCacheLocks.tryAcquire(_lock(key), false).getOrElse(
      throw CacheFailure(CacheFailure.Reason.ContentionExceeded, "queue-car-retirement", key))
    try {
      val state = _state(base)
      _append(base, state.tail, source)
      _write(root.resolve("metadata/generations").resolve(ExtractionGeneration(source).key).resolve("automatic-car.json"),
        Json.obj("schema" -> Json.fromString("cncf.car-extraction-retirement.v1"),
          "digest" -> Json.fromString(source.digest), "profile" -> Json.fromString(source.kind.profile)))
      _save(base, state.copy(tail = state.tail + 1L))
    } finally pin.close()
  }

  def hasRecord(source: SourceGeneration): Boolean = Files.exists(root.resolve("metadata/generations")
    .resolve(ExtractionGeneration(source).key).resolve("automatic-car.json"), java.nio.file.LinkOption.NOFOLLOW_LINKS)

  def pending(source: SourceGeneration): Boolean = {
    val path = root.resolve("metadata/generations").resolve(ExtractionGeneration(source).key).resolve("automatic-car.json")
    if (!Files.isRegularFile(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return false
    try {
      val cursor = _read(path)
      cursor.get[String]("schema").contains("cncf.car-extraction-retirement.v1") &&
        cursor.get[String]("digest").contains(source.digest) && cursor.get[String]("profile").contains(source.kind.profile)
    } catch { case scala.util.control.NonFatal(_) => false }
  }

  def checkpoint(key: String)(use: SourceGeneration => CacheCollectionEntry): CacheCollectionResult = {
    val base = _base(key)
    val pin = ManagedCacheLocks.tryAcquire(_lock(key), false)
    if (pin.isEmpty) return CacheCollectionResult(operations = Vector(CacheOperationEntry(
      "extracted", key, 0L, CacheCollectionDisposition.InUse, "local retirement checkpoint in use", bytesKnown = false)),
      byteLimit = policy.collectionMaxBytes, truncated = true)
    try {
      var state = _state(base)
      // At most the immediately preceding node can be pending: never advance
      // another head until this deletion has succeeded. This also recovers a
      // stop after the durable state rename and before deletion.
      if (state.head > 0L) {
        val pending = _node(base, state.head - 1L)
        try Files.deleteIfExists(pending)
        catch {
          case scala.util.control.NonFatal(error) =>
            return CacheCollectionResult(operations = Vector(CacheOperationEntry("extracted", pending.toString, 0L,
              CacheCollectionDisposition.Failed, error.toString, bytesKnown = false)),
              byteLimit = policy.collectionMaxBytes, truncated = true)
        }
      }
      val bound = math.min(math.min(32, policy.collectionMaxEntries).toLong, state.tail - state.head).toInt
      val results = Vector.newBuilder[CacheCollectionEntry]
      val failures = Vector.newBuilder[CacheOperationEntry]
      var considered = 0
      var selectedbytes = 0L
      var stopped = false
      while (!stopped && considered < bound && selectedbytes < policy.collectionMaxBytes) {
        val oldhead = state.head
        try {
          val source = _source(base, oldhead)
          val entry = use(source)
          results += entry
          considered += 1
          if (entry.disposition == CacheCollectionDisposition.Reclaimed) selectedbytes += entry.bytes
          val retry = entry.disposition != CacheCollectionDisposition.Reclaimed
          if (retry) _append(base, state.tail, source)
          val next = State(state.head + 1L, state.tail + (if (retry) 1L else 0L))
          _save(base, next)
          state = next
          Files.deleteIfExists(_node(base, oldhead))
        } catch {
          case scala.util.control.NonFatal(error) =>
            failures += CacheOperationEntry("extracted", _node(base, oldhead).toString, 0L,
              CacheCollectionDisposition.Failed, error.toString, bytesKnown = false)
            stopped = true
        }
      }
      CacheCollectionResult(results.result(), failures.result(), byteLimit = policy.collectionMaxBytes,
        truncated = stopped || state.head < state.tail, visitedPaths = considered)
    } finally pin.get.close()
  }
}

private[cache] object ManagedCarRetirementQueue {
  final case class State(head: Long, tail: Long)
}
