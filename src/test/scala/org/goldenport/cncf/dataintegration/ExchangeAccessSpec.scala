package org.goldenport.cncf.dataintegration

import io.circe.Json
import java.util.concurrent.TimeUnit
import org.goldenport.cncf.context.{Capability, ExecutionContext, Principal, PrincipalId, SecurityContext}
import org.goldenport.cncf.importer.ExchangeRecordMapping
import org.goldenport.cncf.security.OperationAuthorizationRule
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

class ExchangeAccessAdmission extends org.goldenport.cncf.validation.ValidationDeclarationProvider {
  import org.goldenport.cncf.validation.ValidationMetadataV1.*
  import org.goldenport.cncf.workflow.WorkflowProtocolV1.*
  def declaration: Declaration = Declaration(
    purposes = Some(Set(Purpose.ADMISSION, Purpose.FOCUSED, Purpose.FULL)),
    features = Set(FeatureReference("component:goldenport-cncf", "data-integration-access")),
    durationClass = Some(DurationClass.NORMAL),
    executionRequirement = Some(ExecutionRequirement(Vector.empty,
      RiskLevel("local"), ReasoningLevel.Standard, reviewRequired = false)))
}

@org.goldenport.cncf.validation.annotation.ValidationSpecification(declaration = classOf[ExchangeAccessAdmission])
final class ExchangeAccessSpec extends AnyWordSpec with Matchers {
  import ExchangeAccess.*
  import ExchangeSchemaFixture.*

  private val executor = java.util.concurrent.Executors.newCachedThreadPool((r: Runnable) => {
    val t = new Thread(r, "exchange-access-test")
    t.setDaemon(true)
    t
  })
  private def managed(f: (ExchangeDescriptor.OperationBinding, Option[String], Int) => Vector[Json]): Option[ManagedRead] =
    Some(ManagedRead(executor, (binding, position, _) => new Cursor {
      private val rows = f(binding, position, 1).iterator
      def next(): Option[Json] = if (rows.hasNext) Some(rows.next()) else None
      def close(): Unit = ()
    }))

  private def context(grant: Boolean, user: String = "alice"): ExecutionContext = {
    val base = ExecutionContext.create(SecurityContext.Privilege.User)
    val security = base.security.copy(
      principal = new Principal {
        val id = PrincipalId(user)
        val attributes = Map("authenticated" -> "true")
      },
      capabilities = if (grant) Set(Capability(s"service-grant:consumer:${provider.name}")) else Set.empty
    )
    ExecutionContext.withSecurityContext(base, security)
  }

  "Exchange access" should {
    "deny projected values that do not match the exposed descriptor" in {
      given ExecutionContext = context(true)
      val descriptor = ExchangeDescriptorResolver.resolve(component(), Vector(declaration)).TAKE.head
      val wire = ExchangeRecordMapping.exportRecord(descriptor, "product-snapshot", source).TAKE
      val fields = Set(("SalesOrder", "sales-order-id"), ("SalesOrder", "total"),
        ("SalesOrder", "customer"), ("SalesOrder", "status"))
      val request = Request(descriptor.identity, descriptor.schemaVersion, "product-snapshot", fields)
      def providerFor(row: Json) = Provider(descriptor, "consumer", _ => Some("tenant-a"),
        definitions.map(x => "sales" -> x.copy(operationAuthorization = Some(OperationAuthorizationRule(requireAuthenticated = true)))),
        () => "one", (_, _) => true, (_, _, _) => true, (_, _) => true, (_, _) => true,
        _ => None, managed((_, _, _) => Vector(row)), Budget(2, TimeUnit.SECONDS.toNanos(3)))
      val valid = ExchangeAccess.read(Some(providerFor(wire)), request).toOption.get
      valid.rows.head.hcursor.get[String]("orderId").toOption shouldBe Some("SO-001")
      valid.rows.head.noSpaces should not include "privateNote"
      val badMoney = wire.mapObject(_.add("total", Json.obj(
        "amount" -> Json.fromString("2900"), "currency" -> Json.fromString("JPY"))))
      val badReference = wire.mapObject(_.add("customer", Json.obj(
        "id" -> Json.fromString("C-014"), "target" -> Json.fromString("other.Secret"))))
      val badCode = wire.mapObject(_.add("status", Json.obj(
        "code" -> Json.fromString("OPEN"), "system" -> Json.fromString("other.Secret"))))
      val badPrimitive = wire.mapObject(_.add("orderId", Json.fromInt(123)))
      Vector(badMoney, badReference, badCode, badPrimitive).foreach { row =>
        ExchangeAccess.read(Some(providerFor(row)), request) shouldBe Left(Denied)
      }
    }

    "authorize before callbacks, filter nested fields and reject stale continuations" in {
      given ExecutionContext = context(true)
      val descriptor = ExchangeDescriptorResolver.resolve(component(), Vector(declaration)).TAKE.head
      val wire = ExchangeRecordMapping.exportRecord(descriptor, "product-snapshot", source).TAKE
      var calls = 0
      var revision = "one"
      var state: Option[Continuation] = None
      val fields = Set(("SalesOrder", "sales-order-id"), ("SalesOrder", "lines"), ("SalesLine", "line-id"))
      val request = Request(descriptor.identity, descriptor.schemaVersion, "product-snapshot", fields)
      val binding = Provider(descriptor, "consumer", _ => Some("tenant-a"),
        definitions.map(x => "sales" -> x.copy(operationAuthorization = Some(OperationAuthorizationRule(requireAuthenticated = true)))),
        () => revision, (_, _) => true, (_, _, _) => true, (_, _) => true, (_, _) => true,
        token => if (token == "opaque") state else None, managed((_, _, _) => { calls += 1; Vector(wire) }), Budget(1, Long.MaxValue), () => 0L)
      val root = descriptor.shape("SalesOrder")
      val scalarOrder = root.copy(fields = root.fields.map(f =>
        if (f.identity == "order-date") f.copy(cardinality = ExchangeDescriptor.Cardinality.Ordered(1, Some(2))) else f))
      val scalarDescriptor = new ExchangeDescriptor.Descriptor(descriptor.provider, descriptor.identity,
        descriptor.schemaVersion, descriptor.subject, descriptor.tenantScope, descriptor.sourceIdentity,
        descriptor.sourceProvenance, descriptor.operations,
        descriptor.shapes.map(s => if (s.name == root.name) scalarOrder else s))
      val scalarRequest = request.copy(fields = Set(("SalesOrder", "sales-order-id"), ("SalesOrder", "order-date")))
      val scalarRow = Json.obj("orderId" -> Json.fromString("one"),
        "orderDate" -> Json.arr(Json.fromString("2026-01-01"), Json.fromString("2026-01-02")))
      val scalarResult = ExchangeAccess.read(Some(binding.copy(descriptor = scalarDescriptor,
        read = managed((_, _, _) => Vector(scalarRow)))), scalarRequest).toOption.get
      scalarResult.rows.head.hcursor.get[Vector[String]]("orderDate").toOption.get.size shouldBe 2
      val result = ExchangeAccess.read(Some(binding), request).toOption.get
      result.rows.head.noSpaces should include("lineId")
      result.rows.head.noSpaces should not include "quantity"
      result.schema.toJsonString should not include "quantity"
      result.openApi.noSpaces should not include "quantity"
      result.mcp.noSpaces should not include "quantity"
      calls shouldBe 1
      val scope = Scope(provider.name, descriptor.identity, descriptor.schemaVersion, "product-snapshot",
        "alice", "tenant-a", "consumer", fields, revision)
      state = Some(Continuation(scope, "cursor"))
      ExchangeAccess.read(Some(binding), request.copy(continuation = Some("opaque"))).isRight shouldBe true
      ExchangeAccess.read(Some(binding), request.copy(continuation = Some("modified"))) shouldBe Left(Denied)
      ExchangeAccess.read(Some(binding.copy(tenantFor = _ => Some("tenant-b"))), request.copy(continuation = Some("opaque"))) shouldBe Left(Denied)
      val deniedRows = ExchangeAccess.read(Some(binding.copy(permitTenantRow = (_, _) => false)), request).toOption.get
      deniedRows.rows shouldBe empty
      calls shouldBe 3
      revision = "two"
      ExchangeAccess.read(Some(binding), request.copy(continuation = Some("opaque"))) shouldBe Left(Denied)
      calls shouldBe 3
      ExchangeAccess.read(Some(binding.copy(operations = binding.operations.map { case (_, op) => "other" -> op })), request) shouldBe Left(Denied)
      ExchangeAccess.read(Some(binding.copy(tenantFor = _ => None)), request) shouldBe Left(Denied)
      ExchangeAccess.read(Some(binding.copy(permitOperation = (_, _) => false)), request) shouldBe Left(Denied)
      ExchangeAccess.read(Some(binding.copy(permitField = (_, _, _) => false)), request) shouldBe Left(Denied)
      ExchangeAccess.read(Some(binding.copy(operations = binding.operations.map { case (service, op) =>
        service -> op.copy(operationAuthorization = Some(OperationAuthorizationRule(deny = true)))
      })), request) shouldBe Left(Denied)
      calls shouldBe 3
      ExchangeAccess.read(Some(binding.copy(read = managed((_, _, _) => { revision = "revoked"; Vector(wire) }))), request) shouldBe Left(Denied)
      ExchangeAccess.read(Some(binding.copy(budget = Budget(1, 1), nanoTime = {
        var ticks = 0L; () => { ticks += 1; ticks }
      })), request) shouldBe Left(Denied)
    }

    "reauthorize successive principals and bind continuations to subject and tenant" in {
      val descriptor = ExchangeDescriptorResolver.resolve(component(), Vector(declaration)).TAKE.head
      val fields = Set(("SalesOrder", "sales-order-id"))
      val request = Request(descriptor.identity, descriptor.schemaVersion, "product-snapshot", fields)
      val tenants = Map("alice" -> "tenant-a", "bob" -> "tenant-a", "carol" -> "tenant-b")
      val rows = Vector(
        Json.obj("orderId" -> Json.fromString("a-order"), "tenant" -> Json.fromString("tenant-a")),
        Json.obj("orderId" -> Json.fromString("b-order"), "tenant" -> Json.fromString("tenant-b")))
      val calls = new java.util.concurrent.atomic.AtomicInteger()
      val authorizations = scala.collection.mutable.ArrayBuffer.empty[String]
      val aliceScope = Scope(provider.name, descriptor.identity, descriptor.schemaVersion, "product-snapshot",
        "alice", "tenant-a", "consumer", fields, "one")
      val binding = Provider(descriptor, "consumer", subject => tenants.get(subject.subjectId),
        definitions.map(x => "sales" -> x.copy(operationAuthorization = Some(OperationAuthorizationRule(requireAuthenticated = true)))),
        () => "one", (subject, _) => { authorizations += subject.subjectId; true },
        (_, _, _) => true,
        (subject, row) => row.hcursor.get[String]("tenant").toOption == tenants.get(subject.subjectId),
        (_, _) => true,
        token => if (token == "alice-cursor") Some(Continuation(aliceScope, "position")) else None,
        managed((_, _, _) => { calls.incrementAndGet(); rows }), Budget(4, TimeUnit.SECONDS.toNanos(3)))

      val alice = ExchangeAccess.read(Some(binding), request)(using context(true, "alice")).toOption.get
      alice.rows.map(_.hcursor.get[String]("orderId").toOption.get) shouldBe Vector("a-order")
      val bob = ExchangeAccess.read(Some(binding), request)(using context(true, "bob")).toOption.get
      bob.rows.map(_.hcursor.get[String]("orderId").toOption.get) shouldBe Vector("a-order")
      val carol = ExchangeAccess.read(Some(binding), request)(using context(true, "carol")).toOption.get
      carol.rows.map(_.hcursor.get[String]("orderId").toOption.get) shouldBe Vector("b-order")
      authorizations.toVector shouldBe Vector("alice", "bob", "carol")
      calls.get() shouldBe 3

      val continued = request.copy(continuation = Some("alice-cursor"))
      ExchangeAccess.read(Some(binding), continued)(using context(true, "bob")) shouldBe Left(Denied)
      ExchangeAccess.read(Some(binding), continued)(using context(true, "carol")) shouldBe Left(Denied)
      authorizations.toVector shouldBe Vector("alice", "bob", "carol", "bob", "carol")
      calls.get() shouldBe 3
    }

    "bound scanned rows before filtering and cancel an interruptible blocked read" in {
      given ExecutionContext = context(true)
      val descriptor = ExchangeDescriptorResolver.resolve(component(), Vector(declaration)).TAKE.head
      val wire = ExchangeRecordMapping.exportRecord(descriptor, "product-snapshot", source).TAKE
      val fields = Set(("SalesOrder", "sales-order-id"))
      val request = Request(descriptor.identity, descriptor.schemaVersion, "product-snapshot", fields)
      val pulls = new java.util.concurrent.atomic.AtomicInteger()
      val interrupted = new java.util.concurrent.CountDownLatch(1)
      val binding = Provider(descriptor, "consumer", _ => Some("tenant-a"),
        definitions.map(x => "sales" -> x.copy(operationAuthorization = Some(OperationAuthorizationRule(requireAuthenticated = true)))),
        () => "one", (_, _) => true, (_, _, _) => true, (_, _) => false, (_, _) => true,
        _ => None, Some(ManagedRead(executor, (_, _, _) => new Cursor {
          def next(): Option[Json] = { pulls.incrementAndGet(); Some(wire) }
          def close(): Unit = ()
        })), Budget(2, TimeUnit.SECONDS.toNanos(3)))
      ExchangeAccess.read(Some(binding.copy(read = None)), request) shouldBe Left(Denied)
      val capped = ExchangeAccess.read(Some(binding), request).toOption.get
      capped.rows shouldBe empty
      capped.scanLimitReached shouldBe true
      pulls.get() shouldBe 2
      val started = new java.util.concurrent.CountDownLatch(1)
      val blocked = binding.copy(budget = Budget(2, TimeUnit.MILLISECONDS.toNanos(500)),
        read = Some(ManagedRead(executor, (_, _, _) => new Cursor {
          def next(): Option[Json] = {
            started.countDown()
            try { new java.util.concurrent.CountDownLatch(1).await(); None }
            catch { case e: InterruptedException => interrupted.countDown(); throw e }
          }
          def close(): Unit = ()
        })))
      ExchangeAccess.read(Some(blocked), request) shouldBe Left(Denied)
      started.getCount shouldBe 0L
      interrupted.await(2, TimeUnit.SECONDS) shouldBe true
    }

    "deny a missing service grant before invoking the provider" in {
      given ExecutionContext = context(false)
      val descriptor = ExchangeDescriptorResolver.resolve(component(), Vector(declaration)).TAKE.head
      var calls = 0
      val binding = Provider(descriptor, "consumer", _ => Some("tenant-a"), definitions.map("sales" -> _),
        () => "one", (_, _) => true, (_, _, _) => true, (_, _) => true, (_, _) => true,
        _ => None, managed((_, _, _) => { calls += 1; Vector.empty }), Budget(1, 100))
      ExchangeAccess.read(Some(binding), Request(descriptor.identity, descriptor.schemaVersion, "product-snapshot", Set.empty)) shouldBe Left(Denied)
      calls shouldBe 0
    }
  }
}
