package org.goldenport.cncf.importer

import java.time.{Instant, LocalDate, OffsetDateTime, ZoneId}
import io.circe.Json
import scala.util.Try
import org.goldenport.Consequence
import org.goldenport.cncf.dataintegration.ExchangeDescriptor.*
import org.goldenport.record.Record
import org.goldenport.schema.WebValidationHints

/** Internal typed Import/Export mapping. The operation binding selects a schema, not an invocation. */
private[cncf] object ExchangeRecordMapping {
  private val _date_pattern = "[0-9]{4}-[0-9]{2}-[0-9]{2}"
  private val _instant_pattern =
    _date_pattern + "T[0-9]{2}:[0-9]{2}:[0-9]{2}(\\.[0-9]{1,9})?(Z|[+-][0-9]{2}:[0-9]{2})"

  def exportRecord(descriptor: Descriptor, bindingIdentity: String, source: Record): Consequence[Json] =
    _binding(descriptor, bindingIdentity).flatMap { binding =>
      _encode_object(descriptor, descriptor.shape(binding.shape), source, _path(descriptor, binding))
    }

  def importRecord(descriptor: Descriptor, bindingIdentity: String, json: Json): Consequence[Record] =
    _binding(descriptor, bindingIdentity).flatMap { binding =>
      _decode_object(descriptor, descriptor.shape(binding.shape), json, _path(descriptor, binding))
    }

  def presentTemporal(value: LocalDate | Instant, zone: ZoneId): String = value match {
    case date: LocalDate => date.toString
    case instant: Instant => instant.atZone(zone).toOffsetDateTime.toString
  }

  private def _binding(descriptor: Descriptor, identity: String): Consequence[OperationBinding] =
    _expect(descriptor.operations.find(_.identity == identity), descriptor.identity, "unknown exchange operation binding")

  private def _path(descriptor: Descriptor, binding: OperationBinding): String =
    s"${descriptor.identity}@${descriptor.schemaVersion}/${binding.service}.${binding.operation}/${binding.direction}/${binding.shape}"

  private def _encode_object(descriptor: Descriptor, shape: Shape, value: Any, path: String): Consequence[Json] =
    value match {
      case record: Record =>
        _traverse(shape.fields) { field =>
          val fieldpath = s"$path/${field.name}"
          val members = record.fields.filter(_.key == field.source).map(_.value.single)
          for {
            _ <- _check(members.size <= 1, fieldpath, "duplicate selected field in source Record")
            encoded <- _presence(field, members.headOption, fieldpath) { present =>
              _encode_field(descriptor, field, present, fieldpath)
            }
          } yield encoded.map(field.name -> _)
        }.map(fields => Json.obj(fields.flatten*))
      case _ => Consequence.valueInvalid(s"$path: expected a typed source Record")
    }

  private def _decode_object(descriptor: Descriptor, shape: Shape, value: Json, path: String): Consequence[Record] =
    for {
      obj <- _expect(value.asObject, path, "expected a JSON object")
      _ <- _check(obj.keys.forall(name => shape.fields.exists(_.name == name)), path, "input contains an undeclared field")
      fields <- _traverse(shape.fields) { field =>
        val fieldpath = s"$path/${field.name}"
        _presence(field, obj(field.name), fieldpath) { present =>
          _decode_field(descriptor, field, present, fieldpath)
        }.map(_.map(field.source -> _))
      }
      record <- Record.createC(fields.flatten)
    } yield record

  private def _presence[A, B](field: Field, value: Option[A], path: String)(f: A => Consequence[B]): Consequence[Option[B]] =
    value match {
      case Some(present) => f(present).map(Some(_))
      case None if !field.required => Consequence.success(None)
      case None => Consequence.valueInvalid(s"$path: required field is absent")
    }

  private def _encode_field(descriptor: Descriptor, field: Field, value: Any, path: String): Consequence[Json] =
    field.cardinality match {
      case Cardinality.Ordered(min, max) =>
        val values = value match {
          case vector: Vector[?] => Some(vector)
          case vector: cats.data.NonEmptyVector[?] => Some(vector.toVector)
          case _ => None
        }
        for {
          sequence <- _expect(values, path, "expected an ordered collection")
          _ <- _size(sequence.size, min, max, path)
          encoded <- _traverse(sequence.zipWithIndex) { case (item, index) =>
            _encode_value(descriptor, field, item, s"$path[$index]")
          }
        } yield Json.arr(encoded*)
      case _ => _encode_value(descriptor, field, value, path)
    }

  private def _decode_field(descriptor: Descriptor, field: Field, value: Json, path: String): Consequence[Any] =
    field.cardinality match {
      case Cardinality.Ordered(min, max) =>
        for {
          sequence <- _expect(value.asArray, path, "expected a JSON array")
          _ <- _size(sequence.size, min, max, path)
          decoded <- _traverse(sequence.zipWithIndex) { case (item, index) =>
            _decode_value(descriptor, field, item, s"$path[$index]")
          }
        } yield decoded
      case _ => _decode_value(descriptor, field, value, path)
    }

  private def _encode_value(descriptor: Descriptor, field: Field, value: Any, path: String): Consequence[Json] =
    (field.valueType, value) match {
      case (ValueType.Text, text: String) => _text(text, field.constraints, path).map(Json.fromString)
      case (ValueType.BooleanValue, flag: Boolean) => Consequence.success(Json.fromBoolean(flag))
      case (ValueType.Integer, number: BigInt) => _encode_integer(number, field.constraints, path)
      case (ValueType.Integer, number: Long) => _encode_integer(BigInt(number), field.constraints, path)
      case (ValueType.Integer, number: Int) => _encode_integer(BigInt(number), field.constraints, path)
      case (ValueType.Decimal, number: BigDecimal) => _numeric(number, field.constraints, path).map(Json.fromBigDecimal)
      case (ValueType.Date, date: LocalDate) if date.toString.matches(_date_pattern) =>
        Consequence.success(Json.fromString(date.toString))
      case (ValueType.Instant, instant: Instant) if instant.toString.matches(_instant_pattern) =>
        Consequence.success(Json.fromString(instant.toString))
      case (ValueType.ObjectValue(shape), record: Record) =>
        _encode_object(descriptor, descriptor.shape(shape), record, path)
      case (ValueType.Money, record: Record) =>
        _encode_tagged(record, "amount", "currency", path)(_decimal_value, _.matches("[A-Z]{3}"))
      case (ValueType.Quantity, record: Record) =>
        _encode_tagged(record, "amount", "unit", path)(_decimal_value, _.nonEmpty)
      case (ValueType.Code(system), record: Record) =>
        _encode_tagged(record, "code", "system", path)(_string_value, _ == system)
      case (ValueType.Reference(target), record: Record) =>
        _encode_tagged(record, "id", "target", path)(_string_value, _ == target)
      case _ => Consequence.valueInvalid(s"$path: source value does not represent the declared exchange type")
    }

  private def _decode_value(descriptor: Descriptor, field: Field, value: Json, path: String): Consequence[Any] =
    field.valueType match {
      case ValueType.Text =>
        _expect(value.asString, path, "expected a string").flatMap(_text(_, field.constraints, path))
      case ValueType.BooleanValue => _expect(value.asBoolean, path, "expected a boolean")
      case ValueType.Integer =>
        for {
          number <- _expect(value.asNumber.flatMap(_.toBigInt), path, "expected an exact JSON integer")
          _ <- _numeric(BigDecimal(number), field.constraints, path)
        } yield number
      case ValueType.Decimal =>
        _decimal(value, path).flatMap(_numeric(_, field.constraints, path))
      case ValueType.Date =>
        _expect(value.asString.filter(_.matches(_date_pattern)).flatMap(x => Try(LocalDate.parse(x)).toOption),
          path, "expected a calendar date")
      case ValueType.Instant =>
        _expect(value.asString.filter(_.matches(_instant_pattern)).flatMap { text =>
          Try(OffsetDateTime.parse(text).toInstant).toOption.filter(_.toString.matches(_instant_pattern))
        }, path, "expected a representable instant with an explicit offset")
      case ValueType.ObjectValue(shape) =>
        _decode_object(descriptor, descriptor.shape(shape), value, path)
      case ValueType.Money =>
        _decode_tagged(value, "amount", "currency", path)(_decimal, _.matches("[A-Z]{3}"))
      case ValueType.Quantity =>
        _decode_tagged(value, "amount", "unit", path)(_decimal, _.nonEmpty)
      case ValueType.Code(system) =>
        _decode_tagged(value, "code", "system", path)(_nonempty, _ == system)
      case ValueType.Reference(target) =>
        _decode_tagged(value, "id", "target", path)(_nonempty, _ == target)
    }

  private def _encode_integer(value: BigInt, hints: WebValidationHints, path: String): Consequence[Json] =
    _numeric(BigDecimal(value), hints, path).map(_ => Json.fromBigInt(value))

  private def _decimal(value: Json, path: String): Consequence[BigDecimal] =
    _expect(value.asNumber.flatMap(_.toBigDecimal), path, "expected an exact JSON decimal")

  private def _nonempty(value: Json, path: String): Consequence[String] =
    _expect(value.asString.filter(_.nonEmpty), path, "expected a nonempty string")

  private def _decimal_value(value: Any): Option[Json] = value match {
    case decimal: BigDecimal => Some(Json.fromBigDecimal(decimal))
    case _ => None
  }

  private def _string_value(value: Any): Option[Json] = value match {
    case text: String if text.nonEmpty => Some(Json.fromString(text))
    case _ => None
  }

  private def _encode_tagged(record: Record, value: String, tag: String, path: String)(
    encode: Any => Option[Json],
    valid: String => Boolean
  ): Consequence[Json] = {
    val fields = record.fields
    for {
      _ <- _check(fields.size == 2 && fields.map(_.key).toSet == Set(value, tag), path, "malformed tagged value")
      encoded <- _expect(record.getAny(value).flatMap(encode), s"$path/$value", "invalid tagged value")
      label <- _expect(record.getAny(tag).collect { case text: String if valid(text) => text },
        s"$path/$tag", "invalid semantic tag")
    } yield Json.obj(value -> encoded, tag -> Json.fromString(label))
  }

  private def _decode_tagged[A](json: Json, value: String, tag: String, path: String)(
    decode: (Json, String) => Consequence[A],
    valid: String => Boolean
  ): Consequence[Record] =
    for {
      obj <- _expect(json.asObject.filter(_.keys.toSet == Set(value, tag)), path, "malformed tagged value")
      entry <- _expect(obj(value), s"$path/$value", "missing tagged value")
      decoded <- decode(entry, s"$path/$value")
      label <- _expect(obj(tag).flatMap(_.asString).filter(valid), s"$path/$tag", "invalid semantic tag")
      record <- Record.createC(Vector(value -> decoded, tag -> label))
    } yield record

  private def _size(size: Int, min: Int, max: Option[Int], path: String): Consequence[Unit] =
    _check(size >= min && max.forall(_ >= size), path, "value is outside the declared collection bounds")

  private def _text(value: String, hints: WebValidationHints, path: String): Consequence[String] =
    _size(value.codePointCount(0, value.length), hints.minLength.getOrElse(0), hints.maxLength, path).map(_ => value)

  private def _numeric(value: BigDecimal, hints: WebValidationHints, path: String): Consequence[BigDecimal] =
    _check(hints.min.forall(_ <= value) && hints.max.forall(_ >= value) &&
      hints.step.forall(step => Try(value.bigDecimal.remainder(step.bigDecimal).signum() == 0).getOrElse(false)),
      path, "value is outside the declared numeric constraints").map(_ => value)

  private def _check(value: Boolean, path: String, message: String): Consequence[Unit] =
    if (value) Consequence.unit else Consequence.valueInvalid(s"$path: $message")

  private def _expect[A](value: Option[A], path: String, message: String): Consequence[A] =
    value match {
      case Some(present) => Consequence.success(present)
      case None => Consequence.valueInvalid(s"$path: $message")
    }

  private def _traverse[A, B](values: Vector[A])(f: A => Consequence[B]): Consequence[Vector[B]] =
    Consequence.zipN(values.map(f)).map(_.toVector)
}
