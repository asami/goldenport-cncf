package org.goldenport.cncf.datastore

import java.io.{ByteArrayOutputStream, DataOutputStream}
import java.nio.CharBuffer
import java.nio.charset.{CodingErrorAction, StandardCharsets}
import scala.util.control.NonFatal
import org.goldenport.Consequence

/** Closed, versioned representation of the caller's command arguments.
  * This is data, not admission or authority. The host must obtain the subject
  * from authentication and bind the command and owner independently.
  */
object ComponentMutationArguments {
  sealed trait Value
  case object NullValue extends Value
  final case class Bool(value: Boolean) extends Value
  final case class Integer(value: Long) extends Value
  final case class Text(value: String) extends Value
  final case class Sequence(value: Vector[Value]) extends Value
  final case class ObjectValue(value: Vector[(String, Value)]) extends Value

  private val _resolving = new ThreadLocal[java.lang.Boolean]

  private[cncf] def verifyOutsideResolutionC: Consequence[Unit] =
    if (_resolving.get() == null) Consequence.unit
    else Consequence.stateInvalid("Component Aggregate commands can only use the supplied transaction root")

  private[cncf] def withReadOnlyResolutionC[A](body: => Consequence[A]): Consequence[A] =
    verifyOutsideResolutionC.flatMap { _ =>
      _resolving.set(java.lang.Boolean.TRUE)
      try body
      finally _resolving.remove()
    }

  private val MaxDepth = 32
  private val MaxNodes = 10000
  private val MaxBytes = 1024 * 1024

  /** Object order is immaterial; array order and scalar types are significant.
    * Unsupported, malformed and oversized inputs fail closed.
    */
  def canonicalC(value: Value): Consequence[Vector[Byte]] = {
    try {
      val bytes = new ByteArrayOutputStream()
      val out = new DataOutputStream(bytes)
      var nodes = 0
      def fail(): Nothing = throw new IllegalArgumentException("invalid command arguments")
      def utf8(s: String): Array[Byte] = {
        if (s == null) fail()
        val encoder = StandardCharsets.UTF_8.newEncoder()
          .onMalformedInput(CodingErrorAction.REPORT)
          .onUnmappableCharacter(CodingErrorAction.REPORT)
        val encoded = encoder.encode(CharBuffer.wrap(s))
        if (encoded.remaining() > MaxBytes) fail()
        val result = new Array[Byte](encoded.remaining())
        encoded.get(result)
        result
      }
      def writeBytes(b: Array[Byte]): Unit = {
        out.writeInt(b.length)
        out.write(b)
        if (bytes.size() > MaxBytes) fail()
      }
      def encode(v: Value, depth: Int): Unit = {
        nodes += 1
        if (v == null || depth > MaxDepth || nodes > MaxNodes) fail()
        v match {
          case NullValue => out.writeByte(0)
          case Bool(b) => out.writeByte(1); out.writeBoolean(b)
          case Integer(n) => out.writeByte(2); out.writeLong(n)
          case Text(s) => out.writeByte(3); writeBytes(utf8(s))
          case Sequence(xs) =>
            if (xs == null || xs.size > MaxNodes) fail()
            out.writeByte(4); out.writeInt(xs.size)
            xs.foreach(x => encode(x, depth + 1))
          case ObjectValue(fields) =>
            if (fields == null || fields.size > MaxNodes || fields.exists(_ == null)) fail()
            val names = fields.map(_._1)
            if (names.exists(_ == null) || names.distinct.size != names.size) fail()
            val sorted = fields.sortBy(_._1)
            out.writeByte(5); out.writeInt(sorted.size)
            sorted.foreach { case (name, item) => writeBytes(utf8(name)); encode(item, depth + 1) }
        }
        if (bytes.size() > MaxBytes) fail()
      }
      out.writeByte(1) // encoding version
      encode(value, 0)
      out.flush()
      Consequence.success(bytes.toByteArray.toVector)
    } catch {
      case NonFatal(_) => Consequence.argumentInvalid("Command arguments cannot be canonically encoded")
    }
  }
}
