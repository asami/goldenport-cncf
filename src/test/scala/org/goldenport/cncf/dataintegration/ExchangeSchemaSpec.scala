package org.goldenport.cncf.dataintegration

import java.time.ZoneId
import io.circe.Json
import io.circe.parser.parse
import org.goldenport.Consequence
import org.goldenport.cncf.component.ComponentId
import org.goldenport.cncf.importer.ExchangeRecordMapping
import org.goldenport.cncf.mcp.McpToolCatalog
import org.goldenport.cncf.projection.{OpenApiProjection, SchemaProjection}
import org.goldenport.record.Record
import org.goldenport.schema.{DataType, Schema, WebValidationHints}
import org.scalacheck.{Gen, Prop, Test}
import org.scalatest.GivenWhenThen
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import scala.io.Source
import scala.util.Using

final class ExchangeSchemaSpec extends AnyWordSpec with Matchers with GivenWhenThen {
  import ExchangeDescriptor.*
  import ExchangeSchemaFixture.*

  "Component data exchange" should {
    "derive Document, Data Product, Import/Export, OpenAPI and MCP from a synthetic schema" in {
      Given("a synthetic sales order schema, provider operation metadata and an ordered typed source Record")
      val descriptor = _descriptor()
      val expected = Using.resource(Source.fromResource("component-data-integration/schema-roundtrip.json")) { fixture =>
        parse(fixture.mkString).fold(error => fail(error.message), identity)
      }

      When("the Document and Data Product export the same source through their admitted bindings")
      val document = ExchangeRecordMapping.exportRecord(descriptor, "document-preview", source).TAKE
      val product = ExchangeRecordMapping.exportRecord(descriptor, "product-snapshot", source).TAKE
      val imported = ExchangeRecordMapping.importRecord(descriptor, "document-preview-request", product).TAKE

      Then("the wire fixture round-trips in source order while private and undeclared fields stay excluded")
      document shouldBe expected
      product shouldBe expected
      imported shouldBe source.removeKeys(Set("privateNote", "undeclaredField"))
      descriptor.documents.map(_.binding.direction).toSet shouldBe Set(Direction.Input, Direction.Output)
      descriptor.dataProducts.map(_.binding.identity) shouldBe Vector("product-snapshot")
      descriptor.documents.map(_.root).distinct shouldBe descriptor.dataProducts.map(_.root)
      imported.getRecord("total").flatMap(_.getBigDecimal("amount")) shouldBe Some(amount)
      imported.getAny("orderDate") shouldBe Some(orderDate)
      imported.getAny("observedAt") shouldBe Some(observedAt)

      And("all schema projections preserve the rename, field identities, bounds, types, and operation direction")
      val schema = SchemaProjection.internalExchangeSchema(descriptor)
      schema.getInt("schemaVersion") shouldBe Some(2)
      schema.getVector("shapes").get.collect { case record: Record => record.getString("name").get } shouldBe
        Vector("SalesLine", "SalesOrder")
      val internaljson = parse(schema.toJsonString).fold(error => fail(error.message), identity)
      val shapes = internaljson.hcursor.downField("shapes").focus.get.asArray.get
      val ordershape = shapes.find(_.hcursor.get[String]("name") == Right("SalesOrder")).get
      val fields = ordershape.hcursor.downField("fields").focus.get.asArray.get
      val lines = fields.find(_.hcursor.get[String]("name") == Right("lines")).get
      val reference = lines.hcursor.downField("schema").downField("items").get[String]("$ref").toOption.get
      reference should startWith("#/")
      val resolved = reference.drop(2).split("/").foldLeft(Option(internaljson)) { (current, segment) =>
        val token = segment.replace("~1", "/").replace("~0", "~")
        current.flatMap(value => value.asObject.flatMap(_(token)).orElse(
          value.asArray.flatMap(array => token.toIntOption.flatMap(array.lift))))
      }
      resolved.flatMap(_.hcursor.get[String]("name").toOption) shouldBe Some("SalesLine")
      val openapi = OpenApiProjection.internalExchangeOpenApi(descriptor)
      val mcp = McpToolCatalog.internalExchangeSchemas(descriptor).asArray.get
      val root = openapi.hcursor.downField("components").downField("schemas").downField("SalesOrder")
      val properties = root.downField("properties")
      properties.downField("orderId").get[String]("x-cncf-field-id") shouldBe Right("sales-order-id")
      properties.downField("orderId").get[Int]("maxLength") shouldBe Right(20)
      properties.downField("lines").get[Int]("maxItems") shouldBe Right(5)
      properties.downField("lines").downField("items").get[String]("$ref") shouldBe
        Right("#/components/schemas/SalesLine")
      properties.downField("total").downField("properties").downField("amount").get[String]("type") shouldBe Right("number")
      root.get[Vector[String]]("required").map(_.contains("memo")) shouldBe Right(false)
      openapi.hcursor.get[Vector[Json]]("x-cncf-exchange-operations").toOption.get
        .count(_.hcursor.downField("requestBody").succeeded) shouldBe 1
      val preview = mcp.head.hcursor
      preview.downField("inputSchema").downField("properties").downField("lines").downField("items")
        .get[String]("$ref") shouldBe Right("#/$defs/SalesLine")
      preview.downField("outputSchema").downField("$defs").downField("SalesLine").succeeded shouldBe true
      mcp.last.hcursor.downField("inputSchema").succeeded shouldBe false
      openapi.noSpaces should not include "privateNote"
      mcp.map(_.noSpaces).mkString should not include "undeclaredField"
    }

    "derive every internal projection from a generated SimpleObject schema and record" in {
      val id = org.goldenport.cncf.EntityIdFixtureBridge.fromParts(
        major = "major", minor = "minor",
        collection = org.simplemodeling.model.datatype.EntityCollectionId("major", "minor", "information"),
        entropy = "exchange_schema_information"
      )
      val information = org.goldenport.cncf.information.entity.Information.Builder()
        .withId(id)
        .withDomain("book")
        .withRawData(Record.data("secret" -> "not-exported"))
        .withWorkingData(Record.data("title" -> "internal"))
        .withState(org.goldenport.cncf.information.value.InformationLifecycleState.imported)
        .buildC().TAKE
      val generatedSchema = information.schema()
      val generatedRecord = information.toRecord()
      val shape = ShapeDeclaration("Information", generatedSchema,
        Vector(FieldSelection("domain", "domain")), key = Vector("domain"))
      val bindings = Vector(
        OperationBinding("input", Role.Document, Direction.Input, "sales", "preview", "Information"),
        OperationBinding("document", Role.Document, Direction.Output, "sales", "preview", "Information"),
        OperationBinding("product", Role.DataProduct, Direction.Output, "sales", "snapshot", "Information")
      )
      val decl = Declaration(provider, "information-exchange", 1, "Information", "tenant",
        SourceSchema("Information", "generated-simpleobject", Vector(shape)), bindings)
      val field = org.goldenport.cncf.operation.CmlOperationField("domain", "String")
      val ops = Vector(
        org.goldenport.cncf.operation.CmlOperationDefinition("preview", "QUERY", inputType = "Information",
          outputType = "Information", inputValueKind = "QUERY_VALUE", parameters = Vector(field), resultFields = Vector(field)),
        org.goldenport.cncf.operation.CmlOperationDefinition("sales.snapshot", "QUERY", inputType = "Unit",
          outputType = "Information", inputValueKind = "QUERY_VALUE", resultFields = Vector(field))
      )
      val owner = component(ops)
      val descriptor = ExchangeDescriptorResolver.resolve(owner, Vector(decl)).TAKE.head
      val document = ExchangeRecordMapping.exportRecord(descriptor, "document", generatedRecord).TAKE
      val product = ExchangeRecordMapping.exportRecord(descriptor, "product", generatedRecord).TAKE
      document shouldBe Json.obj("domain" -> Json.fromString("book"))
      product shouldBe document
      ExchangeRecordMapping.importRecord(descriptor, "input", document).TAKE shouldBe Record.data("domain" -> "book")
      descriptor.documents should have size 2
      descriptor.dataProducts should have size 1
      val schema = SchemaProjection.internalExchangeSchema(descriptor).toJsonString
      val openapi = OpenApiProjection.internalExchangeOpenApi(descriptor).noSpaces
      val mcp = McpToolCatalog.internalExchangeSchemas(descriptor).noSpaces
      Vector(schema, openapi, mcp).foreach { projection =>
        projection should include("domain")
        projection should not include "rawData"
        projection should not include "nameAttributes"
      }
      document.noSpaces should not include "secret"
      val invalid = decl.copy(source = decl.source.copy(shapes = Vector(shape.copy(
        fields = Vector(FieldSelection("missing", "missing")), key = Vector.empty))))
      _failure(ExchangeDescriptorResolver.resolve(owner, Vector(invalid))) should include("field selection does not match a source column")
    }

    "keep decimal amounts exact across JSON and apply an explicit zone only at presentation" in {
      Given("an exchange descriptor and decimal amounts that exceed double precision")
      val descriptor = _descriptor()
      val generator = for {
        tail <- Gen.choose(1, 9999999)
        scale <- Gen.choose(9, 25)
      } yield BigDecimal(BigInt("90071992547409923456789") + tail, scale)

      When("each value crosses the export, serialized JSON and import boundary")
      val property = Prop.forAll(generator) { decimal =>
        val record = source.upsertSingle("total", Record.data("amount" -> decimal, "currency" -> "JPY"))
        val wire = ExchangeRecordMapping.exportRecord(descriptor, "document-preview", record).toOption
        val read = wire.flatMap(value => parse(value.noSpaces).toOption)
          .flatMap(value => ExchangeRecordMapping.importRecord(descriptor, "product-snapshot", value).toOption)
        read.flatMap(_.getRecord("total")).flatMap(_.getBigDecimal("amount")).contains(decimal)
      }

      Then("the exact decimals survive, dates stay calendar dates, and the instant is only localized for display")
      Test.check(Test.Parameters.default.withMinSuccessfulTests(60), property).passed shouldBe true
      ExchangeRecordMapping.presentTemporal(observedAt, ZoneId.of("Asia/Tokyo")) should startWith("2026-12-23T08:15:30")
      ExchangeRecordMapping.presentTemporal(observedAt, ZoneId.of("America/Los_Angeles")) should startWith("2026-12-22T15:15:30")
      ExchangeRecordMapping.presentTemporal(orderDate, ZoneId.of("Asia/Tokyo")) shouldBe "2026-12-22"
    }

    "reject lossy values and distinguish absent, explicit null and ordered collection values" in {
      Given("a typed source order and its valid exported JSON")
      val descriptor = _descriptor()
      val json = ExchangeRecordMapping.exportRecord(descriptor, "document-preview", source).TAKE
      val lossy = source.upsertSingle("total", Record.data("amount" -> 2900.25d, "currency" -> "JPY"))
      val duplicate = source.concatPreservingFields(Record.data("id" -> "SO-002"))

      When("untyped amounts, duplicate fields, wrong tags, absent required fields and incompatible JSON appear")
      _failure(ExchangeRecordMapping.exportRecord(descriptor, "document-preview", lossy)) should include("total/amount")
      _failure(ExchangeRecordMapping.exportRecord(descriptor, "document-preview", duplicate)) should include("orderId")
      val invalid = Vector(
        "memo" -> Json.Null,
        "observedAt" -> Json.fromString("2026-12-22T23:15:30"),
        "orderDate" -> Json.fromString("2026-02-30"),
        "customer" -> Json.obj("id" -> Json.fromString("C-014"), "target" -> Json.fromString("sales.Supplier")),
        "status" -> Json.obj("code" -> Json.fromString("OPEN"), "system" -> Json.fromString("other")),
        "total" -> Json.obj("amount" -> Json.fromString("2900"), "currency" -> Json.fromString("JPY")),
        "lines" -> Json.arr()
      )

      Then("failures report the admitted field path and never produce a partial imported Record")
      invalid.foreach { case (name, value) =>
        _failure(ExchangeRecordMapping.importRecord(descriptor, "product-snapshot",
          json.mapObject(_.add(name, value)))) should include(s"/$name")
      }
      _failure(ExchangeRecordMapping.importRecord(descriptor, "product-snapshot",
        json.mapObject(_.remove("total")))) should include("total")
      _failure(ExchangeRecordMapping.importRecord(descriptor, "product-snapshot",
        json.mapObject(_.add("undeclaredField", Json.fromString("extra"))))) should include("undeclared field")
    }

    "reject ambiguous metadata and preserve canonical shapes across enumeration orders" in {
      Given("equivalent declarations and CML metadata in different enumeration orders")
      val reordered = declaration.copy(
        operations = declaration.operations.reverse,
        source = declaration.source.copy(shapes = declaration.source.shapes.reverse.map(x => x.copy(fields = x.fields.reverse)))
      )
      val cml = definitions.reverse.map(x => x.copy(parameters = x.parameters.reverse, resultFields = x.resultFields.reverse))

      When("both enumerate selections from the same ordered synthetic schema")
      val descriptor = _descriptor()
      val other = ExchangeDescriptorResolver.resolve(component(cml), Vector(reordered)).TAKE.head

      Then("the validated descriptors and dialect schemas are identical and ambiguous definitions fail with context")
      other shouldBe descriptor
      OpenApiProjection.internalExchangeOpenApi(other).noSpaces shouldBe OpenApiProjection.internalExchangeOpenApi(descriptor).noSpaces
      _failure(ExchangeDescriptorResolver.resolve(component(), Vector(declaration, declaration))) should include("duplicate contract")
      _failure(ExchangeDescriptorResolver.resolve(component(definitions :+ definitions.head), Vector(declaration))) should
        include("sales.preview")
      _failure(ExchangeDescriptorResolver.resolve(component(), Vector(declaration.copy(
        provider = ComponentId("org.goldenport.fixture.Other"))))) should include("provider")

      And("a conflicting rename, type, exclusion, constraint, cardinality or unresolved shape fails")
      val order = declaration.source.shapes.head
      val renamed = order.copy(fields = order.fields.updated(1, order.fields(1).copy(nameOverride = Some("orderId"))))
      _failure(_with_root(renamed)) should include("duplicate projected field name orderId")
      val retyped = order.copy(fields = order.fields.updated(1, order.fields(1).copy(semanticType = Some(ValueType.Decimal))))
      _failure(_with_root(retyped)) should include("SalesOrder/total")
      _failure(_with_root(order.copy(exclusions = Vector("id")))) should include("sales-order-id")
      _failure(_with_root(order.copy(exclusions = Vector("missing")))) should include("exclusion")
      val constrained = _change_cml("id", _.copy(validation = WebValidationHints(minLength = Some(40))))
      _failure(ExchangeDescriptorResolver.resolve(component(constrained), Vector(declaration))) should include("SalesOrder/id")
      val multiple = _change_cml("lines", _.copy(multiplicity = "*"))
      _failure(ExchangeDescriptorResolver.resolve(component(multiple), Vector(declaration))) should include("SalesOrder/lines")
      _failure(ExchangeDescriptorResolver.resolve(component(), Vector(declaration.copy(source =
        declaration.source.copy(shapes = Vector(order)))))) should include("SalesOrder/lines")
      val columns = order.schema.columns.map { column =>
        if (column.name.value == "lines") column.copy(domain = column.domain.copy(datatype = DataType.Named("SalesOrder")))
        else column
      }
      _failure(_with_root(order.copy(schema = Schema(columns)))) should include("cyclic")
    }

    "leave existing public discovery unchanged when the descriptor is derived internally" in {
      Given("a component using existing public schema, OpenAPI and MCP discovery")
      val owner = component()
      val schema = SchemaProjection.project(owner)
      val openapi = OpenApiProjection.projectComponent(owner)
      val mcp = McpToolCatalog.toolsForComponent(owner)
      ExchangeDescriptorResolver.resolve(owner, Vector.empty).TAKE shouldBe empty

      When("the component's typed exchange descriptor is resolved for internal use")
      val descriptor = ExchangeDescriptorResolver.resolve(owner, Vector(declaration)).TAKE.head

      Then("internal bindings exist and the public discovery output is unchanged")
      descriptor.operations should have size 3
      SchemaProjection.project(owner) shouldBe schema
      OpenApiProjection.projectComponent(owner) shouldBe openapi
      McpToolCatalog.toolsForComponent(owner) shouldBe mcp
      openapi should not include "sales-order-exchange"
    }
  }

  private def _descriptor(): Descriptor =
    ExchangeDescriptorResolver.resolve(component(), Vector(declaration)).TAKE.head

  private def _with_root(root: ShapeDeclaration): Consequence[Vector[Descriptor]] =
    ExchangeDescriptorResolver.resolve(component(), Vector(declaration.copy(source =
      declaration.source.copy(shapes = Vector(root, declaration.source.shapes.last)))))

  private def _change_cml(name: String, f: org.goldenport.cncf.operation.CmlOperationField =>
    org.goldenport.cncf.operation.CmlOperationField): Vector[org.goldenport.cncf.operation.CmlOperationDefinition] =
    definitions.map(definition => definition.copy(resultFields =
      definition.resultFields.map(field => if (field.name == name) f(field) else field)))

  private def _failure[A](value: Consequence[A]): String = value match {
    case Consequence.Failure(conclusion) => conclusion.observation.getEffectiveMessage.getOrElse("")
    case Consequence.Success(result) => fail(s"expected exchange admission failure, got $result")
  }
}
