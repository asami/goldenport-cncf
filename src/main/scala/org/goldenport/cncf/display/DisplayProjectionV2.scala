package org.goldenport.cncf.display

import java.util.{Currency, Locale}
import org.goldenport.Consequence
import org.simplemodeling.model.datatype.EntityId
import scala.util.control.NonFatal

/** Typed projection for the selected v2 List and Detail features. Sources and
  * callbacks contain only the provider's authorized, immutable View values.
  * Projection has no read, write or command-dispatch authority of its own.
  */
object DisplayProjectionV2 {
  val definitionIdentity: String = "cncf.logical-ui-generated.v2"
  val modelIdentity: String = "cncf.display-model.v2"
  val version: Int = 2

  final case class Label(key: String, default: String, translations: Map[String, String]) {
    def resolve(context: PresentationContext): String = context.locale.flatMap { value =>
      translations.get(value).orElse(translations.get(Locale.forLanguageTag(value).getLanguage))
    }.getOrElse(default)
  }

  enum ValueKind {
    case Text, Number, Money, Quantity
  }

  enum Value(val kind: ValueKind) {
    case Text(value: String) extends Value(ValueKind.Text)
    case Number(value: BigDecimal) extends Value(ValueKind.Number)
    case Money(amount: BigDecimal, currency: Currency) extends Value(ValueKind.Money)
    case Quantity(value: BigDecimal, unit: String) extends Value(ValueKind.Quantity)
  }

  final case class FieldBinding[A](id: String, label: Label, kind: ValueKind, read: A => Value)
  final case class RowBinding[A](resource: A => DisplayModel.Resource, fields: Vector[FieldBinding[A]])
  final case class GroupBinding[A, B](id: String, title: Label, rows: A => Vector[B],
    lineNumber: B => Int, fields: Vector[FieldBinding[B]], action: Option[ActionBinding[B]])

  final case class QuantityInput(unit: String, minimum: Int, maximum: Int)
  final case class ActionBinding[A](id: String, label: Label,
    operation: DisplayBusinessOperation.OperationReference, quantity: QuantityInput,
    available: A => DisplayModel.ActionAvailability)

  final case class ListDefinition[A](screenId: String, title: Label, detailScreenId: String,
    row: RowBinding[A])
  final case class DetailDefinition[A, B](screenId: String, title: Label, row: RowBinding[A],
    group: GroupBinding[A, B])

  final case class Field(id: String, label: String, value: Value)
  final case class ListItem(resource: DisplayModel.Resource, fields: Vector[Field])
  final case class ListModel(screenId: String, title: String, detailScreenId: String, items: Vector[ListItem])
  final case class DetailModel(screenId: String, title: String, resource: DisplayModel.Resource,
    fields: Vector[Field], group: Group)
  final case class Group(id: String, title: String, rows: Vector[GroupRow])
  final case class RowKey(entityId: EntityId, lineNumber: Int)
  final case class GroupRow(key: RowKey, fields: Vector[Field], action: Option[Action])

  /** An inert descriptor. The operation still checks the current principal,
    * line membership, quantity and observed Entity revision on execution.
    */
  final case class Action(id: String, label: String, operation: DisplayBusinessOperation.OperationReference,
    quantity: QuantityInput, availability: DisplayModel.ActionAvailability)

  enum Refresh {
    case Pending(expected: DisplayModel.Resource)
    case Ready(model: DetailModel)
  }

  final class Admitted[A, B, C] private[DisplayProjectionV2](
    private val _list: ListDefinition[A],
    private val _detail: DetailDefinition[B, C]
  ) {
    def projectListC(source: Vector[A], context: PresentationContext): Consequence[ListModel] = _project_c("list") {
      for {
        items <- _traverse(source) { value =>
          val resource = _list.row.resource(value)
          _fields_c(_list.row.fields, value, context).map(fields => ListItem(resource, fields))
        }
        _ <- _unique_c(items.map(_.resource.entityId), "list.resources")
      } yield ListModel(_list.screenId, _list.title.resolve(context), _list.detailScreenId, items)
    }

    def projectDetailC(source: B, context: PresentationContext): Consequence[DetailModel] = _project_c("detail") {
      val resource = _detail.row.resource(source)
      val group = _detail.group
      val numbered = group.rows(source).map(row => group.lineNumber(row) -> row)
      for {
        fields <- _fields_c(_detail.row.fields, source, context)
        _ <- if (numbered.forall(_._1 > 0)) Consequence.unit else _invalid_c("detail.group.lineNumber")
        _ <- _unique_c(numbered.map(_._1), "detail.group.lineNumber")
        rows <- _traverse(numbered) { case (number, value) =>
          _fields_c(group.fields, value, context).map { cells =>
            val action = group.action.map { binding =>
              Action(binding.id, binding.label.resolve(context), binding.operation,
                binding.quantity, binding.available(value))
            }
            GroupRow(RowKey(resource.entityId, number), cells, action)
          }
        }
      } yield DetailModel(_detail.screenId, _detail.title.resolve(context), resource,
        fields, Group(group.id, group.title.resolve(context), rows))
    }

    /** Assess a single independent reread. The caller owns any bounded retry.
      * A newer committed revision can supersede the expected revision.
      */
    def refreshC(expected: DisplayModel.Resource, observed: DetailModel): Consequence[Refresh] =
      if (expected.entityId != observed.resource.entityId || observed.screenId != _detail.screenId)
        _invalid_c("detail.refresh.resource")
      else if (observed.resource.revision.value < expected.revision.value)
        Consequence.success(Refresh.Pending(expected))
      else Consequence.success(Refresh.Ready(observed))
  }

  def admitC[A, B, C](identity: String, abiVersion: Int, list: ListDefinition[A],
    detail: DetailDefinition[B, C]): Consequence[Admitted[A, B, C]] = for {
    _ <- if (identity == definitionIdentity && abiVersion == version) Consequence.unit else _invalid_c("definition.abi")
    _ <- if (_nonempty(list.screenId) && _nonempty(detail.screenId) &&
        list.screenId != detail.screenId && list.detailScreenId == detail.screenId) Consequence.unit
      else _invalid_c("definition.screens")
    _ <- _label_c(list.title, "list.title")
    _ <- _label_c(detail.title, "detail.title")
    _ <- _bindings_c(list.row.fields, "list.fields")
    _ <- _bindings_c(detail.row.fields, "detail.fields")
    _ <- if (_nonempty(detail.group.id)) Consequence.unit else _invalid_c("detail.group.id")
    _ <- _label_c(detail.group.title, "detail.group.title")
    _ <- _bindings_c(detail.group.fields, "detail.group.fields")
    _ <- detail.group.action.fold(Consequence.unit) { action =>
      for {
        _ <- if (_nonempty(action.id) && _nonempty(action.operation.service) &&
            _nonempty(action.operation.operation) && _nonempty(action.quantity.unit) &&
            action.quantity.minimum <= action.quantity.maximum) Consequence.unit
          else _invalid_c("detail.group.action")
        _ <- _label_c(action.label, "detail.group.action.label")
      } yield ()
    }
  } yield new Admitted(list, detail)

  private def _bindings_c[A](fields: Vector[FieldBinding[A]], path: String): Consequence[Unit] = for {
    _ <- _unique_c(fields.map(_.id), path)
    _ <- _traverse(fields) { field =>
      if (_nonempty(field.id)) _label_c(field.label, path + ".label")
      else _invalid_c(path + ".id")
    }
  } yield ()

  private def _label_c(label: Label, path: String): Consequence[Unit] = {
    val valid = _nonempty(label.key) && _nonempty(label.default) &&
      label.translations.forall { case (key, value) =>
        _nonempty(key) && Locale.forLanguageTag(key).toLanguageTag == key && _nonempty(value)
      }
    if (valid) Consequence.unit else _invalid_c(path)
  }

  private def _fields_c[A](fields: Vector[FieldBinding[A]], source: A,
    context: PresentationContext): Consequence[Vector[Field]] = _traverse(fields) { field =>
    val value = field.read(source)
    val valid = value match {
      case Value.Quantity(_, unit) => _nonempty(unit)
      case _ => true
    }
    if (field.kind == value.kind && valid) Consequence.success(Field(field.id, field.label.resolve(context), value))
    else _invalid_c("projection.field.value")
  }

  private def _project_c[A](path: String)(body: => Consequence[A]): Consequence[A] =
    try body
    catch { case NonFatal(_) => _invalid_c(path + ".binding") }

  private def _nonempty(value: String): Boolean =
    value.nonEmpty && value == value.trim && !value.exists(_.isControl)

  private def _unique_c[A](values: Vector[A], path: String): Consequence[Unit] =
    if (values.distinct.size == values.size) Consequence.unit else _invalid_c(path)

  private def _invalid_c[A](path: String): Consequence[A] =
    Consequence.argumentInvalid(s"Invalid Display v2 value at $path")

  private def _traverse[A, B](source: Vector[A])(f: A => Consequence[B]): Consequence[Vector[B]] =
    source.foldLeft(Consequence.success(Vector.empty[B])) { (result, entry) =>
      result.flatMap(values => f(entry).map(values :+ _))
    }
}
