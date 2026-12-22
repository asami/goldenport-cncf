package org.goldenport.cncf.dataintegration

import org.goldenport.Consequence
import org.goldenport.cncf.component.Component
import org.goldenport.cncf.operation.CmlOperationField
import org.goldenport.schema.{Column, DataConfidentiality, Multiplicity, WebValidationHints}

private[cncf] object ExchangeDescriptorResolver {
  import ExchangeDescriptor.*

  private val _maximum_shape_depth = 32
  private val _scalar_names = Set("string", "boolean", "integer", "decimal", "date", "instant", "money", "quantity", "code", "reference")

  def resolve(component: Component, declarations: Vector[Declaration]): Consequence[Vector[Descriptor]] = {
    val ordered = declarations.sortBy(x => (x.identity, x.schemaVersion))
    for {
      _ <- _unique(ordered.map(x => s"${x.identity}@${x.schemaVersion}"), component.componentId.name, "contract")
      descriptors <- _traverse(ordered)(_resolve(component, _))
    } yield descriptors
  }

  private def _resolve(component: Component, declaration: Declaration): Consequence[Descriptor] = {
    val path = s"${declaration.identity}@${declaration.schemaVersion}"
    val schemas = declaration.source.shapes.sortBy(_.name)
    val operations = declaration.operations.sortBy(_.identity)
    for {
      _ <- _check(declaration.provider == component.componentId, path, "provider does not own this component")
      _ <- _check(_identifier(declaration.identity) && declaration.schemaVersion > 0 &&
        Vector(declaration.subject, declaration.tenantScope, declaration.source.identity, declaration.source.provenance)
          .forall(_.trim.nonEmpty), path, "invalid contract identity, version, subject, tenant or schema provenance")
      _ <- _check(operations.nonEmpty && schemas.nonEmpty, path, "operations and source shapes are required")
      _ <- _unique(schemas.map(_.name), path, "shape")
      _ <- _unique(operations.map(_.identity), path, "operation binding")
      _ <- _unique(operations.map(x => s"${x.service}.${x.operation}/${x.direction}"), path, "operation direction")
      shapes <- _traverse(schemas)(_shape(_, schemas.map(_.name).toSet, path))
      _ <- _validate_graph(shapes, path)
      admitted <- _traverse(operations)(_bind(component, shapes, _, path))
      resolved <- _merge_bindings(shapes, admitted, path)
    } yield new Descriptor(
      declaration.provider, declaration.identity, declaration.schemaVersion, declaration.subject,
      declaration.tenantScope, declaration.source.identity, declaration.source.provenance, operations, resolved
    )
  }

  private def _shape(declaration: ShapeDeclaration, names: Set[String], contract: String): Consequence[Shape] = {
    val path = s"$contract/${declaration.name}"
    val columns = declaration.schema.columns
    val selected = declaration.fields.filterNot(field => declaration.exclusions.contains(field.source))
    for {
      _ <- _check(_identifier(declaration.name) && !_scalar_names(_scalar_name(declaration.name)), path, "invalid or reserved shape name")
      _ <- _unique(columns.map(_.name.value), path, "source column")
      _ <- _unique(declaration.fields.map(_.source), path, "source binding")
      _ <- _unique(declaration.fields.map(_.identity), path, "field identity")
      _ <- _unique(declaration.exclusions, path, "exclusion")
      _ <- _check(declaration.exclusions.forall(name => columns.exists(_.name.value == name)),
        path, "exclusion does not match a source column")
      _ <- _check(declaration.fields.forall(field => columns.exists(_.name.value == field.source)),
        path, "field selection does not match a source column")
      _ <- _check(selected.nonEmpty, path, "shape has no selected fields")
      _ <- _unique(selected.map(field => field.nameOverride.getOrElse(field.source)), path, "projected field name")
      fields <- _traverse(columns.flatMap(column => selected.find(_.source == column.name.value).map(column -> _))) {
        case (column, selection) => _field(column, selection, names, path)
      }
      _ <- _unique(declaration.key, path, "key member")
      _ <- _traverse(declaration.key) { key =>
        _check(fields.exists(field => field.identity == key && field.cardinality == Cardinality.Required &&
          (field.valueType match {
            case ValueType.ObjectValue(_) | ValueType.Money | ValueType.Quantity => false
            case _ => true
          })), s"$path/$key", "key must select a required scalar field")
      }
    } yield Shape(declaration.name, fields, declaration.key)
  }

  private def _field(column: Column, selection: FieldSelection, names: Set[String], parent: String): Consequence[Field] = {
    val path = s"$parent/${selection.source}"
    val name = selection.nameOverride.getOrElse(selection.source)
    for {
      _ <- _check(_identifier(selection.identity) && _identifier(name), path, "invalid field identity or name override")
      datatype <- _value_type(column.domain.datatype.name, selection.semanticType, names, path)
      cardinality <- _cardinality(_multiplicity(column.domain.multiplicity), path)
      _ <- _check(column.web.required.forall(_ == _required(cardinality)) &&
        (!column.web.multiple || _ordered(cardinality)), path, "source presence conflicts with multiplicity")
      _ <- _check(column.domain.constraints.isEmpty && column.web.values.isEmpty, path,
        "source constraints require an exchange representation")
      _ <- _validate_constraints(datatype, column.web.validation, path)
    } yield Field(selection.identity, selection.source, name, datatype, cardinality, column.web.validation,
      _strictest(Vector(column.confidentiality, column.web.confidentiality)))
  }

  private def _bind(
    component: Component,
    shapes: Vector[Shape],
    binding: OperationBinding,
    contract: String
  ): Consequence[(String, Vector[Field])] = {
    val path = s"$contract/${binding.service}.${binding.operation}/${binding.direction}"
    val services = component.protocol.services.services.filter(_.name == binding.service)
    val protocolmatches = services.flatMap(_.operations.operations.toVector.filter(_.name == binding.operation))
    val qualified = s"${binding.service}.${binding.operation}"
    val bareowners = component.protocol.services.services.flatMap(_.operations.operations.toVector.filter(_.name == binding.operation))
    val cmlmatches = component.operationDefinitions.filter(x => x.name == qualified || x.name == binding.operation)
    for {
      _ <- _check(_identifier(binding.identity) && services.size == 1 && protocolmatches.size == 1,
        path, "expected one explicitly bound protocol operation")
      cml <- _one(cmlmatches, path, "CML definition")
      _ <- _check(cml.name == qualified || bareowners.size == 1, path, "unqualified CML definition is ambiguous")
      shape <- _one(shapes.filter(_.name == binding.shape), path, s"source shape ${binding.shape}")
      definition = binding.direction match {
        case Direction.Input => cml.inputType -> cml.parameters
        case Direction.Output => cml.outputType -> cml.resultFields
      }
      typename = definition._1
      members = definition._2
      _ <- _check(typename == shape.name, path, s"CML type $typename does not identify shape ${shape.name}")
      _ <- _unique(members.map(_.name), path, "CML field")
      fields <- _traverse(shape.fields) { field =>
        val fieldpath = s"$path/${shape.name}/${field.source}"
        for {
          member <- _one(members.filter(_.name == field.source), fieldpath, "CML field")
          _ <- _match_cml(field, member, shapes.map(_.name).toSet, fieldpath)
          confidentiality <- member.confidentiality match {
            case None => Consequence.success(field.confidentiality)
            case Some(label) => _one(DataConfidentiality.parse(label).toVector, fieldpath, "recognized confidentiality")
          }
        } yield field.copy(constraints = member.validation, confidentiality = confidentiality)
      }
    } yield shape.name -> fields
  }

  private def _match_cml(field: Field, member: CmlOperationField, names: Set[String], path: String): Consequence[Unit] =
    for {
      _ <- _value_type(member.datatype, Some(field.valueType), names, path)
      cardinality <- _cardinality(member.multiplicity, path)
      _ <- _check(cardinality == field.cardinality && member.required.forall(_ == field.required) &&
        member.update.isEmpty, path, "CML field presence, nullability or cardinality conflicts with source")
      _ <- _validate_constraints(field.valueType, member.validation, path)
    } yield ()

  private def _merge_bindings(
    shapes: Vector[Shape],
    bindings: Vector[(String, Vector[Field])],
    contract: String
  ): Consequence[Vector[Shape]] =
    _traverse(shapes) { shape =>
      _traverse(shape.fields) { field =>
        val sources = field +: bindings.filter(_._1 == shape.name).flatMap(_._2.filter(_.identity == field.identity))
        val hints = sources.map(_.constraints).filterNot(_.isEmpty).distinct
        _check(hints.size <= 1, s"$contract/${shape.name}/${field.source}", "conflicting source and CML constraints")
          .map(_ => field.copy(
            constraints = hints.headOption.getOrElse(WebValidationHints.empty),
            confidentiality = _strictest(sources.map(_.confidentiality))
          ))
      }.map(fields => shape.copy(fields = fields))
    }

  private def _validate_graph(shapes: Vector[Shape], contract: String): Consequence[Unit] = {
    val index = shapes.map(shape => shape.name -> shape).toMap
    val depths = scala.collection.mutable.Map.empty[String, Int]
    def _depth_(name: String, visited: Set[String], path: Vector[String]): Consequence[Int] = {
      val location = s"$contract/${(path :+ name).mkString("/")}"
      if (visited(name) || path.size >= _maximum_shape_depth)
        Consequence.argumentInvalid(s"$location: cyclic or excessively deep source shape")
      else depths.get(name) match {
        case Some(depth) =>
          _check(path.size + depth <= _maximum_shape_depth, location, "excessively deep source shape").map(_ => depth)
        case None =>
          _traverse(index(name).fields.collect { case Field(_, source, _, ValueType.ObjectValue(target), _, _, _) =>
            source -> target
          }) { case (source, target) =>
            _depth_(target, visited + name, path :+ s"$name.$source")
          }.map { children =>
            val depth = 1 + children.maxOption.getOrElse(0)
            depths.update(name, depth)
            depth
          }
      }
    }
    _traverse(shapes)(shape => _depth_(shape.name, Set.empty, Vector.empty)).map(_ => ())
  }

  private def _value_type(
    name: String,
    declared: Option[ValueType],
    shapes: Set[String],
    path: String
  ): Consequence[ValueType] = {
    val scalar = _scalar_name(name)
    val inferred = if (shapes(name)) Some(ValueType.ObjectValue(name)) else scalar match {
      case "string" => Some(ValueType.Text)
      case "boolean" => Some(ValueType.BooleanValue)
      case "integer" => Some(ValueType.Integer)
      case "decimal" => Some(ValueType.Decimal)
      case "date" => Some(ValueType.Date)
      case "instant" => Some(ValueType.Instant)
      case "money" => Some(ValueType.Money)
      case "quantity" => Some(ValueType.Quantity)
      case _ => None
    }
    declared match {
      case Some(value @ ValueType.Code(system)) if scalar == "code" && system.trim.nonEmpty => Consequence.success(value)
      case Some(value @ ValueType.Reference(target)) if scalar == "reference" && target.trim.nonEmpty => Consequence.success(value)
      case Some(value) if inferred.contains(value) => Consequence.success(value)
      case None if inferred.nonEmpty => _one(inferred.toVector, path, "semantic type")
      case _ => Consequence.argumentInvalid(s"$path: unsupported or conflicting exchange type $name")
    }
  }

  private def _scalar_name(value: String): String =
    value.toLowerCase(java.util.Locale.ROOT) match {
      case "bigdecimal" => "decimal"
      case "bigint" => "integer"
      case "localdate" => "date"
      case kind => kind
    }

  private def _strictest(values: Vector[DataConfidentiality]): DataConfidentiality =
    values.maxBy(_.ordinal)

  private def _multiplicity(multiplicity: Multiplicity): String = multiplicity match {
    case Multiplicity.Range(from, to) => s"$from..$to"
    case value => value.mark
  }

  private def _cardinality(mark: String, path: String): Consequence[Cardinality] = mark match {
    case "1" | "One" | "1..1" => Consequence.success(Cardinality.Required)
    case "?" | "ZeroOne" | "0..1" | "0,1" => Consequence.success(Cardinality.Optional)
    case "*" | "ZeroMore" | "0..*" => Consequence.success(Cardinality.Ordered(0, None))
    case "+" | "OneMore" | "1..*" => Consequence.success(Cardinality.Ordered(1, None))
    case _ =>
      val bounds = mark.split("\\.\\.", -1).toVector
      bounds match {
        case Vector(min, max) => (min.toIntOption, max.toIntOption) match {
          case (Some(a), Some(b)) if a >= 0 && b >= a && b >= 2 =>
            Consequence.success(Cardinality.Ordered(a, Some(b)))
          case _ => Consequence.argumentInvalid(s"$path: unsupported cardinality $mark")
        }
        case _ => Consequence.argumentInvalid(s"$path: unsupported cardinality $mark")
      }
  }

  private def _required(cardinality: Cardinality): Boolean = cardinality match {
    case Cardinality.Optional | Cardinality.Ordered(0, _) => false
    case _ => true
  }

  private def _ordered(cardinality: Cardinality): Boolean = cardinality match {
    case Cardinality.Ordered(_, _) => true
    case _ => false
  }

  private def _validate_constraints(datatype: ValueType, hints: WebValidationHints, path: String): Consequence[Unit] = {
    val numeric = datatype == ValueType.Decimal || datatype == ValueType.Integer
    val lengths = datatype == ValueType.Text
    _check(hints.pattern.isEmpty &&
      (numeric || (hints.min.isEmpty && hints.max.isEmpty && hints.step.isEmpty)) &&
      (lengths || (hints.minLength.isEmpty && hints.maxLength.isEmpty)) &&
      hints.min.forall(min => hints.max.forall(_ >= min)) && hints.step.forall(_ > 0) &&
      hints.minLength.forall(_ >= 0) && hints.maxLength.forall(_ >= hints.minLength.getOrElse(0)),
      path, "invalid or unrepresentable exchange constraints")
  }

  private def _identifier(value: String): Boolean =
    value.matches("[A-Za-z0-9_.-]+")

  private def _unique(values: Vector[String], path: String, kind: String): Consequence[Unit] = {
    val duplicates = values.groupBy(identity).collect { case (value, entries) if entries.size > 1 => value }.toVector.sorted
    _check(duplicates.isEmpty, path, s"duplicate $kind ${duplicates.mkString(", ")}")
  }

  private def _one[A](values: Vector[A], path: String, kind: String): Consequence[A] = values match {
    case Vector(value) => Consequence.success(value)
    case _ => Consequence.argumentInvalid(s"$path: expected exactly one $kind, found ${values.size}")
  }

  private def _check(value: Boolean, path: String, message: => String): Consequence[Unit] =
    if (value) Consequence.unit else Consequence.argumentInvalid(s"$path: $message")

  private def _traverse[A, B](values: Vector[A])(f: A => Consequence[B]): Consequence[Vector[B]] =
    Consequence.zipN(values.map(f)).map(_.toVector)
}
