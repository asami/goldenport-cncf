package org.goldenport.cncf.dataintegration

import org.goldenport.Consequence
import org.goldenport.cncf.component.Component
import org.goldenport.cncf.operation.CmlEntityRelationshipDefinition
import org.goldenport.schema.{Column, DataConfidentiality, Multiplicity, Schema}

/** Product-independent model evidence. Missing semantics never imply additivity. */
object DefaultLineProduct {
  import ExchangeDescriptor.*
  enum Identity { case Root, ParentLocal }
  enum Aggregation { case Additive, NonAdditive }
  final case class FieldSemantics(identity: Option[Identity] = None, aggregation: Option[Aggregation] = None)
  final case class Entity(name: String, schema: Schema, fields: Map[String, FieldSemantics])
  final case class Model(entities: Vector[Entity], relationships: Vector[CmlEntityRelationshipDefinition], provenance: String)
  final case class Derived(descriptor: Descriptor, grain: String, measures: Vector[String],
    rootExcluded: Vector[String], lineExcluded: Vector[String], units: Map[String, String] = Map.empty)

  def derive(component: Component, identity: String, version: Int, subject: String, tenant: String,
      model: Model, binding: OperationBinding): Consequence[Derived] = {
    def valid(x: String): Boolean = x != null && x.nonEmpty && x == x.trim && x.length <= 512
    def public(c: Column): Boolean = c.confidentiality == DataConfidentiality.Public &&
      c.web.confidentiality == DataConfidentiality.Public && !c.web.hidden && !c.web.system
    def name(c: Column): String = c.name.value
    def validKey(c: Column): Boolean = public(c) && c.domain.multiplicity == Multiplicity.One &&
      Set("string", "integer").contains(c.domain.datatype.name.toLowerCase(java.util.Locale.ROOT))
    def bad[A]: Consequence[A] = Consequence.configurationInvalid("Default line product requires unambiguous typed model semantics")
    if (component == null || model == null || model.entities == null || model.relationships == null ||
        binding == null || binding.role != Role.DataProduct || binding.direction != Direction.Output ||
        !valid(identity) || !valid(subject) || !valid(tenant) || !valid(model.provenance) ||
        model.entities.exists(e => e == null || !valid(e.name) || e.schema == null || e.fields == null) ||
        model.relationships.exists(_ == null) || model.entities.map(_.name).distinct.size != model.entities.size)
      return bad
    val relationships = model.relationships.filter(r => r.kind == CmlEntityRelationshipDefinition.KindComposition &&
      r.targetModelKind == CmlEntityRelationshipDefinition.TargetModelKindValue &&
      r.storageMode == CmlEntityRelationshipDefinition.StorageEmbeddedValueObject)
    if (relationships.size != 1) return bad
    val rel = relationships.head
    if (rel.valueField == null || rel.multiplicity == null || !valid(rel.sourceEntityName) ||
        !valid(rel.targetEntityName)) return bad
    val root = model.entities.find(_.name == rel.sourceEntityName).getOrElse(return bad)
    val line = model.entities.find(_.name == rel.targetEntityName).getOrElse(return bad)
    if (root eq line) return bad
    val roots = root.schema.columns
    val lines = line.schema.columns
    def metadataValid(e: Entity): Boolean = {
      val names = e.schema.columns.map(name)
      names.distinct.size == names.size && e.fields.forall((key, value) => names.contains(key) && value != null &&
        value.identity != null && value.aggregation != null && !(value.identity.nonEmpty && value.aggregation.nonEmpty))
    }
    if (!metadataValid(root) || !metadataValid(line)) return bad
    val member = rel.valueField.toVector.flatMap(n => roots.filter(c => name(c) == n))
    def matchingMany(m: Multiplicity, declared: String): Boolean = m match {
      case Multiplicity.OneMore => declared == "+" || declared == "1..*"
      case Multiplicity.ZeroMore => declared == "*" || declared == "0..*"
      case Multiplicity.Range(min, max) => max > 1 && declared == s"$min..$max"
      case _ => false
    }
    if (member.size != 1 || member.head.domain.datatype.name != line.name ||
        !rel.multiplicity.exists(m => matchingMany(member.head.domain.multiplicity, m))) return bad
    val rootKeys = roots.filter(c => root.fields.get(name(c)).exists(_.identity.contains(Identity.Root)))
    val lineKeys = lines.filter(c => line.fields.get(name(c)).exists(_.identity.contains(Identity.ParentLocal)))
    if (rootKeys.size != 1 || lineKeys.size != 1 || !validKey(rootKeys.head) || !validKey(lineKeys.head) ||
        name(rootKeys.head) == name(lineKeys.head) || lines.exists(c => name(c) == name(rootKeys.head)) ||
        root.fields.values.exists(_.identity.contains(Identity.ParentLocal)) || line.fields.values.exists(_.identity.contains(Identity.Root))) return bad
    val selectedMeasures = lines.filter(c => public(c) && line.fields.get(name(c)).exists(_.aggregation.contains(Aggregation.Additive)))
    if (selectedMeasures.isEmpty || selectedMeasures.exists(c => c.domain.multiplicity != Multiplicity.One ||
        !Set("integer", "decimal", "money", "quantity").contains(c.domain.datatype.name.toLowerCase(java.util.Locale.ROOT)))) return bad
    val columns = Vector(rootKeys.head, lineKeys.head) ++ selectedMeasures
    val shape = ShapeDeclaration(binding.shape, Schema(columns), columns.map(c => FieldSelection(name(c), name(c))),
      key = Vector(name(rootKeys.head), name(lineKeys.head)))
    val declaration = Declaration(component.componentId, identity, version, subject, tenant,
      SourceSchema(subject, model.provenance, Vector(shape)), Vector(binding))
    ExchangeDescriptorResolver.resolve(component, Vector(declaration)).map { descriptors =>
      Derived(descriptors.head, s"${root.name}.${rel.valueField.get}", selectedMeasures.map(name),
        roots.map(name).filterNot(_ == name(rootKeys.head)), lines.map(name).filterNot(n => columns.exists(c => name(c) == n)))
    }
  }
}
