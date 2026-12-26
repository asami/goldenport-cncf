package org.goldenport.cncf.dataintegration

import java.nio.charset.StandardCharsets.UTF_8
import scala.util.control.NonFatal
import io.circe.{Json, parser}
import org.goldenport.Consequence
import org.goldenport.cncf.component.{Component, ComponentLocalFirstClassLoader}
import org.goldenport.cncf.operation.CmlEntityRelationshipDefinition
import org.goldenport.schema.{Column, DataConfidentiality, DataType, Multiplicity, Schema, ValueDomain}
import org.goldenport.value.BaseContent

/** Source semantics generated with the component, admitted only from its own CAR main JAR. */
object CarSourceLineModel {
  import DefaultLineProduct.*
  private val MaxBytes = 1024 * 1024
  private def fail(): Nothing = throw new IllegalArgumentException("Invalid CAR source model")
  private def valid(s: String): Boolean = s != null && s.matches("[A-Za-z_][A-Za-z0-9_]*")
  private def obj(j: Json, required: Set[String], optional: Set[String] = Set.empty): Unit = {
    val keys = j.asObject.getOrElse(fail()).keys.toSet
    if (!required.subsetOf(keys) || !keys.subsetOf(required ++ optional)) fail()
  }
  private def str(j: Json, key: String): String = j.hcursor.get[String](key).toOption.filter(s => s.nonEmpty && s == s.trim).getOrElse(fail())
  private def arr(j: Json, key: String): Vector[Json] = j.hcursor.get[Vector[Json]](key).toOption.getOrElse(fail())
  private def mult(s: String): Multiplicity = s match {
    case "1" => Multiplicity.One
    case "?" | "0..1" => Multiplicity.ZeroOne
    case "*" | "0..*" => Multiplicity.ZeroMore
    case "+" | "1..*" => Multiplicity.OneMore
    case x if x.matches("[0-9]+\\.\\.[0-9]+") =>
      val p = x.split("\\.\\."); val a = p(0).toInt; val b = p(1).toInt
      if (a < 0 || b <= a || b <= 1) fail() else Multiplicity.Range(a, b)
    case _ => fail()
  }
  private def entity(name: String, key: String, fs: Vector[Json], identity: Identity): (Entity, Map[String, String]) = {
    if (!valid(name) || !valid(key) || fs.isEmpty) fail()
    val fields = fs.map { f =>
      obj(f, Set("name", "type", "multiplicity", "confidentiality"), Set("measure"))
      val n = str(f, "name"); val t = str(f, "type"); val m = mult(str(f, "multiplicity"))
      if (!valid(n) || !valid(t)) fail()
      val confidentiality = DataConfidentiality.parse(str(f, "confidentiality")).getOrElse(fail())
      val measure = f.hcursor.downField("measure").focus.map { v =>
        obj(v, Set("kind", "unit", "aggregation"))
        val kind = str(v, "kind"); val unit = str(v, "unit"); val agg = str(v, "aggregation")
        val primitive = t.toLowerCase(java.util.Locale.ROOT)
        if (!Set("money", "quantity")(kind) || !(Set("int", "integer", "long", "decimal")(primitive) || primitive == kind) ||
            m != Multiplicity.One || !unit.matches("[A-Za-z0-9][A-Za-z0-9._/-]{0,31}")) fail()
        if (kind == "money") {
          if (!unit.matches("[A-Z]{3}")) fail()
          try java.util.Currency.getInstance(unit) catch { case NonFatal(_) => fail() }
        }
        val a = agg match { case "additive" => Aggregation.Additive; case "nonadditive" => Aggregation.NonAdditive; case _ => fail() }
        (kind, unit, a)
      }
      val dtype = measure.map(_._1).getOrElse(t.toLowerCase(java.util.Locale.ROOT)) match {
        case "entityid" | "string" => DataType.Named("String")
        case "int" | "integer" | "long" => DataType.Named("Integer")
        case "decimal" => DataType.Named("Decimal")
        case "money" => DataType.Named("Money")
        case "quantity" => DataType.Named("Quantity")
        case _ => DataType.Named(t)
      }
      if (n == key && measure.nonEmpty) fail()
      val col = Column(BaseContent.simple(n), ValueDomain(dtype, m), confidentiality = confidentiality)
      val sem = if (n == key) FieldSemantics(identity = Some(identity)) else FieldSemantics(aggregation = measure.map(_._3))
      (n, col, sem, measure.map(_._2))
    }
    if (fields.map(_._1).distinct.size != fields.size || !fields.exists(_._1 == key)) fail()
    (Entity(name, Schema(fields.map(_._2)), fields.map(x => x._1 -> x._3).toMap),
      fields.flatMap(x => x._4.map(x._1 -> _)).toMap)
  }

  private[dataintegration] def decode(text: String, id: String, root: String,
      available: Vector[CmlEntityRelationshipDefinition]): (Model, Map[String, String]) = {
    if (!valid(id) || !valid(root) || text == null || text.getBytes(UTF_8).length > MaxBytes || available == null) fail()
    val json = parser.parse(text).toOption.getOrElse(fail())
    obj(json, Set("version", "roots"))
    if (!json.hcursor.get[Int]("version").toOption.contains(1)) fail()
    val roots = arr(json, "roots")
    val selected = roots.filter(x => x.hcursor.get[String]("name").toOption.contains(root))
    if (selected.size != 1) fail()
    val r = selected.head
    obj(r, Set("name", "key", "fields", "lines"))
    val candidates = arr(r, "lines")
    if (candidates.size != 1) fail()
    val line = candidates.head
    obj(line, Set("member", "name", "key", "fields"))
    val member = str(line, "member"); val lineName = str(line, "name")
    if (!valid(member) || !valid(lineName)) fail()
    val relationships = available.filter(x => x.sourceEntityName == root &&
      x.kind == CmlEntityRelationshipDefinition.KindComposition && x.targetModelKind == CmlEntityRelationshipDefinition.TargetModelKindValue &&
      x.storageMode == CmlEntityRelationshipDefinition.StorageEmbeddedValueObject)
    if (relationships.size != 1 || relationships.head.targetEntityName != lineName || !relationships.head.valueField.contains(member)) fail()
    val (rootEntity, _) = entity(root, str(r, "key"), arr(r, "fields"), Identity.Root)
    val (lineEntity, units) = entity(lineName, str(line, "key"), arr(line, "fields"), Identity.ParentLocal)
    (Model(Vector(rootEntity, lineEntity), relationships, s"car-source-model-v1:$id:$root"), units)
  }

  def derive(component: Component, root: String, identity: String, version: Int, subject: String, tenant: String,
      binding: ExchangeDescriptor.OperationBinding): Consequence[Derived] = {
    try {
      if (component == null || !valid(root)) fail()
      val id = component.componentId.localId.value()
      if (!valid(id)) fail()
      if (!component.artifactMetadata.exists(m => (m.sourceType == "car" || m.sourceType == "sar+car") &&
          m.archivePath.nonEmpty && m.componentId.contains(component.componentId))) fail()
      val owner = (Vector(component.getClass) ++ component.factoryOption.toVector.map(_.getClass)).find { c =>
        c.getClassLoader match {
          case l: ComponentLocalFirstClassLoader =>
            val origin = Option(c.getProtectionDomain).flatMap(x => Option(x.getCodeSource)).map(_.getLocation)
            origin.exists(x => l.getURLs.headOption.contains(x) && x.getProtocol == "file" && x.getPath.endsWith(".jar"))
          case _ => false
        }
      }.getOrElse(fail())
      val loader = owner.getClassLoader
      val klass = loader.loadClass(owner.getPackageName + "." + id + "DataIntegrationModel")
      val origin = owner.getProtectionDomain.getCodeSource.getLocation
      if ((klass.getClassLoader ne loader) || Option(klass.getProtectionDomain).flatMap(x => Option(x.getCodeSource)).map(_.getLocation) != Some(origin) ||
          !classOf[java.util.function.Supplier[?]].isAssignableFrom(klass)) fail()
      val text = klass.getDeclaredConstructor().newInstance().asInstanceOf[java.util.function.Supplier[?]].get() match {
        case s: String if s.getBytes(UTF_8).length <= MaxBytes => s
        case _ => fail()
      }
      val (model, units) = decode(text, id, root, component.relationshipDefinitions)
      DefaultLineProduct.derive(component, identity, version, subject, tenant,
        model, binding)
        .map(d => d.copy(units = units.filter((k, _) => d.measures.contains(k))))
    } catch { case NonFatal(_) => Consequence.configurationInvalid("Invalid or unavailable CAR source model") }
  }
}
