package org.goldenport.cncf.dataintegration

import org.goldenport.cncf.component.ComponentId
import org.goldenport.schema.{DataConfidentiality, Schema, WebValidationHints}

private[cncf] object ExchangeDescriptor {
  enum Role {
    case Document, DataProduct
  }

  enum Direction {
    case Input, Output
  }

  enum ValueType {
    case Text, BooleanValue, Integer, Decimal, Date, Instant, Money, Quantity
    case Code(system: String)
    case Reference(target: String)
    case ObjectValue(shape: String)
  }

  enum Cardinality {
    case Required, Optional
    case Ordered(minItems: Int, maxItems: Option[Int])
  }

  final case class FieldSelection(
    identity: String,
    source: String,
    nameOverride: Option[String] = None,
    semanticType: Option[ValueType] = None
  )

  final case class ShapeDeclaration(
    name: String,
    schema: Schema,
    fields: Vector[FieldSelection],
    exclusions: Vector[String] = Vector.empty,
    key: Vector[String] = Vector.empty
  )

  final case class OperationBinding(
    identity: String,
    role: Role,
    direction: Direction,
    service: String,
    operation: String,
    shape: String
  )

  final case class SourceSchema(identity: String, provenance: String, shapes: Vector[ShapeDeclaration])

  final case class Declaration(
    provider: ComponentId,
    identity: String,
    schemaVersion: Int,
    subject: String,
    tenantScope: String,
    source: SourceSchema,
    operations: Vector[OperationBinding]
  )

  final case class Field(
    identity: String,
    source: String,
    name: String,
    valueType: ValueType,
    cardinality: Cardinality,
    constraints: WebValidationHints,
    confidentiality: DataConfidentiality
  ) {
    def required: Boolean = cardinality match {
      case Cardinality.Optional | Cardinality.Ordered(0, _) => false
      case _ => true
    }
  }

  final case class Shape(name: String, fields: Vector[Field], key: Vector[String])

  final case class DocumentDescriptor(binding: OperationBinding, root: Shape)

  final case class DataProductDescriptor(binding: OperationBinding, root: Shape)

  final class Descriptor private[dataintegration] (
    val provider: ComponentId,
    val identity: String,
    val schemaVersion: Int,
    val subject: String,
    val tenantScope: String,
    val sourceIdentity: String,
    val sourceProvenance: String,
    val operations: Vector[OperationBinding],
    val shapes: Vector[Shape]
  ) {
    private val _shapes_by_name = shapes.map(x => x.name -> x).toMap

    def documents: Vector[DocumentDescriptor] =
      operations.collect { case binding if binding.role == Role.Document => DocumentDescriptor(binding, shape(binding.shape)) }

    def dataProducts: Vector[DataProductDescriptor] =
      operations.collect { case binding if binding.role == Role.DataProduct => DataProductDescriptor(binding, shape(binding.shape)) }

    def shape(name: String): Shape = _shapes_by_name(name)

    private def _semantic_identity =
      (provider, identity, schemaVersion, subject, tenantScope, sourceIdentity, sourceProvenance, operations, shapes)

    override def equals(other: Any): Boolean = other match {
      case that: Descriptor => _semantic_identity == that._semantic_identity
      case _ => false
    }

    override def hashCode(): Int = _semantic_identity.hashCode()
  }
}
