package org.goldenport.cncf.workflow

import org.goldenport.Consequence
import org.goldenport.cncf.component.ComponentId
import org.goldenport.cncf.context.ExecutionContext
import org.goldenport.cncf.datastore.*
import org.goldenport.cncf.workflow.WorkflowInstancePersistence.*
import org.goldenport.cncf.workflow.WorkflowMechanicalTransition.*
import org.goldenport.cncf.workflow.WorkflowResultJsonV1.PayloadCodec
import org.goldenport.record.Record
import org.simplemodeling.model.datatype.EntityRevision

/**
 * Private borrowed adapter: prepares a pair, never owns or commits a store.
 * @since   Oct.  2, 2026
 * @version Dec.  2, 2026
 */
private[workflow] final class WorkflowMechanicalTransitionDataStorePersistence[A] private (
  store: DataStore & EntityConditionalTransitionDataStore,
  configuration: Configuration, component: ComponentId, operation: StateMachineOperationIdentity,
  instances: WorkflowInstanceDataStorePersistence, catalog: WorkflowInstanceRecordJsonV1.Catalog,
  instancecollection: DataStore.CollectionId, checkpointcollection: DataStore.CollectionId,
  codec: PayloadCodec[A], owner: DataStoreComponentOwner, receiptlimits: WorkflowMechanicalReceiptLimits
)(using ExecutionContext) {
  import WorkflowInstanceDataStorePersistence.{configurationField, recordField,
    revisionField, storageText, storageJsonC}
  import WorkflowMechanicalTransitionDataStorePersistence.payloadField
  private val _receipt_limits = receiptlimits

  def prepareC(intent: Intent[A]): Consequence[WorkflowPreparedDataStoreTransition[Receipt[A]]] = {
    for {
      _ <- if (intent != null && intent.current != null) Consequence.unit
        else Consequence.stateConflict("Mechanical intent target is missing")
      // Re-read the actual native instance; the caller's data is not a guard witness.
      loaded <- instances.load(configuration, intent.current.identity)
      current <- loaded.map(Consequence.success).getOrElse(Consequence.stateConflict("Mechanical instance is absent"))
      receipt <- _admit_loaded_c_unchecked(component, operation, intent.copy(configuration = configuration, current = current))
      receiptbytes <- WorkflowMechanicalTransitionJsonV2.encodeC(receipt, codec, _receipt_limits)
      nextbytes = WorkflowInstanceRecordJsonV1._encode_unchecked(receipt.next)
      key <- keyC(receipt.reference)
      expected <- EntityRevision.createC(current.revision.value + 1L)
      nextrevision <- expected.nextC
      root <- DataStoreConditionalRoot.create(owner, instancecollection, DataStore.StringEntryId(current.identity.value),
        revisionField, Some(expected), Vector.empty,
        Record.dataAuto(recordField -> storageText(nextbytes)), nextrevision)
      successor = Record.dataAuto(revisionField -> 1L,
        payloadField -> storageText(receiptbytes))
      pair <- DataStoreConditionalTransitionPlan.create(root, DataStoreConditionalSuccessor.Create(owner,
        checkpointcollection, DataStore.StringEntryId(key), revisionField, successor),
        correlation = DataStoreConditionalCorrelation("workflow-mechanical-transition"))
    } yield WorkflowPreparedDataStoreTransition.create(store, pair, changed => changed match {
      case DataStoreConditionalTransitionResult.Transitioned(rootvalue, successorvalue) => for {
        actual <- instances.decodeC(rootvalue, receipt.next.identity)
        retained <- _decode_logical_c(successorvalue, receipt.reference, Some(actual)).map(_._1)
        _ <- if (retained.current == receipt.current && retained.next == actual && actual == receipt.next)
          Consequence.unit else Consequence.stateConflict("Mechanical transition revision readback differs")
      } yield retained
      case _ => Consequence.stateConflict("Mechanical revision or checkpoint Create was refused")
    })
  }

  def loadRetainedC(reference: Reference): Consequence[Option[(Receipt[A], InstanceRecord)]] = {
    for {
      key <- keyC(reference)
      row <- store.load(checkpointcollection, DataStore.StringEntryId(key))
      retained <- row match {
        case None => Consequence.success(None)
        case Some(value) => _decode_stored_c(value, reference).map(Some(_))
      }
    } yield retained
  }

  private def _decode_stored_c(stored: Record, reference: Reference): Consequence[(Receipt[A], InstanceRecord)] = for {
    key <- keyC(reference)
    _ <- if (stored.getString("id").contains(key) &&
        Vector("id", revisionField, payloadField).forall(field => stored.fields.count(_.key == field) == 1)) Consequence.unit
      else Consequence.stateConflict("Mechanical checkpoint physical identity or envelope differs")
    receipt <- _decode_logical_c(Record(stored.fields.filterNot(_.key == "id")), reference, None)
  } yield receipt

  /** Verified native pairs already carry/check the physical target separately;
    * ordinary loads must consume the physical target first.
    */
  private def _decode_logical_c(stored: Record, reference: Reference, committed: Option[InstanceRecord]):
      Consequence[(Receipt[A], InstanceRecord)] = for {
    _ <- if (Vector(revisionField, payloadField).forall(field => stored.fields.count(_.key == field) == 1))
      Consequence.unit else Consequence.stateConflict("Mechanical checkpoint consumed envelope fields are ambiguous")
    revision <- WorkflowContinuationDataStorePersistence.revisionBinding.revision(stored)
    // Legacy configurationPayload is inert; current host binding owns policy.
    _ <- if (revision.value == 1L) Consequence.unit
      else Consequence.stateConflict("Mechanical checkpoint native envelope differs")
    payload <- stored.getString(payloadField).map(Consequence.success)
      .getOrElse(Consequence.stateConflict("Mechanical checkpoint payload is absent"))
    raw <- storageJsonC(payload)
    json <- WorkflowMechanicalTransitionJsonV1._parse_bounded_c(raw, _receipt_limits)
    pair <- json.hcursor.get[String]("schemaVersion").toOption match {
      case Some(WorkflowMechanicalTransitionJsonV1.schemaVersion) => for {
        receipt <- WorkflowMechanicalTransitionJsonV1._decode_json_c(json, catalog, codec)
        _ <- _binding_c(reference, receipt.reference, receipt.component, receipt.operation)
        latest <- _instance_c(receipt.next.identity, committed)
      } yield receipt -> latest
      case Some(WorkflowMechanicalTransitionJsonV2.schemaVersion) => for {
        retained <- WorkflowMechanicalTransitionJsonV2.decodeC(json, codec)
        _ <- _binding_c(reference, retained.reference, retained.component, retained.operation)
        latest <- _instance_c(retained.instance, committed)
        previous <- latest._at_revision_c(retained.previous)
        next <- latest._at_revision_c(retained.next)
        receipt <- _admit_loaded_c_unchecked(component, operation, Intent(configuration, retained.reference,
          previous, retained.previous, next.history.last, retained.payload))
        _ <- if (receipt.next == next) Consequence.unit
          else Consequence.stateConflict("Mechanical checkpoint history transition differs")
      } yield receipt -> latest
      case _ => Consequence.stateConflict("Unsupported mechanical receipt schema")
    }
  } yield pair

  private def _binding_c(expected: Reference, actual: Reference, owner: ComponentId,
    action: StateMachineOperationIdentity): Consequence[Unit] =
    if (actual == expected && owner == component && action == operation) Consequence.unit
    else Consequence.stateConflict("Mechanical checkpoint owner, operation or reference differs")

  private def _instance_c(identity: InstanceIdentity, committed: Option[InstanceRecord]): Consequence[InstanceRecord] =
    committed match {
      case Some(row) if row.identity == identity => Consequence.success(row)
      case Some(_) => Consequence.stateConflict("Mechanical checkpoint points to another instance")
      case None => instances.load(configuration, identity).flatMap(_.map(Consequence.success)
        .getOrElse(Consequence.stateConflict("Retained mechanical instance is absent")))
    }
}

private[workflow] object WorkflowMechanicalTransitionDataStorePersistence {
  val payloadField = "mechanicalPayload"
  def bindC[A](store: DataStore, configuration: Configuration, component: ComponentId,
    operation: StateMachineOperationIdentity, definitions: Vector[DefinitionBinding],
    instances: DataStore.CollectionId, checkpoints: DataStore.CollectionId, codec: PayloadCodec[A],
    owner: DataStoreComponentOwner)(using ExecutionContext): Consequence[WorkflowMechanicalTransitionDataStorePersistence[A]] = {
    for {
      _ <- (instances, checkpoints) match {
        case (a: DataStore.CollectionId.EntityStore, b: DataStore.CollectionId.EntityStore)
            if a.collectionName != b.collectionName => Consequence.unit
        case _ => Consequence.configurationInvalid("Mechanical pair requires distinct explicit EntityStore collections")
      }
      compound <- store match {
        case value: EntityConditionalTransitionDataStore if store.isAccept(instances) && store.isAccept(checkpoints) =>
          Consequence.success(value.asInstanceOf[DataStore & EntityConditionalTransitionDataStore])
        case _ => Consequence.configurationInvalid("Mechanical pair requires the same canonical compound provider")
      }
      catalog <- WorkflowInstanceRecordJsonV1.catalogC(definitions)
      adapter <- WorkflowInstanceDataStorePersistence.bindC(store, configuration, definitions, instances)
      limits <- configuration.mechanicalReceiptLimitsC
    } yield new WorkflowMechanicalTransitionDataStorePersistence(compound, configuration, component, operation,
      adapter, catalog, instances, checkpoints, codec, owner, limits)
  }
}
