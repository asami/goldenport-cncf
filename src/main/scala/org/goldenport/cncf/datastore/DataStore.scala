package org.goldenport.cncf.datastore

import scala.collection.immutable.VectorMap
import java.time.Instant
import org.goldenport.Consequence
import org.goldenport.text.Presentable
import org.goldenport.id.UniversalId
import org.goldenport.record.{Field, Record}
import org.goldenport.cncf.context.ExecutionContext
import org.goldenport.cncf.unitofwork.{CommitParticipant, CommitRecorder, PrepareResult, TransactionContext}
import org.simplemodeling.model.datatype.{EntityCollectionId, EntityRevision}
import scala.util.control.NonFatal

/*
 * @since   Jan.  6, 2026
 *  version Jan. 10, 2026
 *  version Feb. 25, 2026
 *  version May.  2, 2026
 *  version Jul. 26, 2026
 *  version Aug.  5, 2026
 *  version Sep. 29, 2026
 *  version Oct. 18, 2026
 * @version Dec.  4, 2026
 * @author  ASAMI, Tomoharu
 */
trait DataStore extends CommitParticipant {
  import DataStore.*

  def isAccept(cid: CollectionId): Boolean

  /** Record key returned by this provider for an explicitly declared storage name. */
  def recordKey(storageName: String): String = storageName

  def create(
    collection: CollectionId,
    id: EntryId,
    record: Record
  )(using ctx: ExecutionContext): Consequence[Unit]
  def load(
    collection: CollectionId,
    id: EntryId
  )(using ctx: ExecutionContext): Consequence[Option[Record]]
  def save(
    collection: CollectionId,
    id: EntryId,
    record: Record
  )(using ctx: ExecutionContext): Consequence[Unit]
  def update(
    collection: CollectionId,
    id: EntryId,
    changes: Record
  )(using ctx: ExecutionContext): Consequence[Unit]
  def delete(
    collection: CollectionId,
    id: EntryId
  )(using ctx: ExecutionContext): Consequence[Unit]

  protected final def record_prepare(
    recorder: CommitRecorder
  ): PrepareResult = {
    recorder.record("DataStore.prepare")
    PrepareResult.Prepared
  }

  protected final def record_commit(
    recorder: CommitRecorder
  ): Unit =
    recorder.record("DataStore.commit")

  protected final def record_abort(
    recorder: CommitRecorder
  ): Unit =
    recorder.record("DataStore.abort")
}

object DataStore {
  sealed trait CollectionId extends Presentable {
    def collectionName: String
  }
  object CollectionId {
    case class Instance(name: String) extends
        UniversalId("sys", "sys", "datastore", name, Instant.EPOCH)
        with CollectionId {
      def collectionName = name
    }
    case class EntityStore(id: EntityCollectionId) extends CollectionId {
      def collectionName = id.name
      def print = id.print
    }

    def apply(name: String): CollectionId = Instance(name)
  }

  sealed trait EntryId extends Presentable
  object EntryId {
    def apply(uid: UniversalId): EntryId = UniversalEntryId(uid)

    def parse(p: String): Consequence[EntryId] =
      Consequence(_parse_universal_id(p).getOrElse(StringEntryId(p)))

    private def _parse_universal_id(p: String): Option[UniversalEntryId] = {
      val parts = p.split("-").toVector
      val (major, minor, kind, subkindopt, timestampstr, entropy) = parts.length match {
        case 5 =>
          (parts(0), parts(1), parts(2), Option.empty[String], parts(3), parts(4))
        case 6 =>
          (parts(0), parts(1), parts(2), Some(parts(3)), parts(4), parts(5))
        case _ =>
          return None
      }
      try {
        val timestamp = Instant.ofEpochMilli(timestampstr.toLong)
        val parsedparts = UniversalId.Parts(
          major,
          minor,
          kind,
          subkindopt,
          timestamp,
          entropy
        )
        val uid = subkindopt match {
          case Some(sk) =>
            new UniversalId(major, minor, kind, sk) {
              override def parts = parsedparts
              override def value = parsedparts.value
            }
          case None =>
            new UniversalId(major, minor, kind) {
              override def parts = parsedparts
              override def value = parsedparts.value
            }
        }
        Some(UniversalEntryId(uid))
      } catch {
        case NonFatal(_) => None
      }
    }
  }
  case class StringEntryId(id: String) extends EntryId {
    def print = Presentable.print(id)
  }
  case class UniversalEntryId(id: UniversalId) extends EntryId {
    def print = id.print
  }
  case class DataStoreEntryId(
    major: String,
    minor: String,
    collection: String
  ) extends UniversalId(major, minor, "datastore", collection) with EntryId

  def noop(
    recorder: CommitRecorder = CommitRecorder.noop
  ): DataStore =
    new NoopDataStore(recorder)

  def inMemory(
    recorder: CommitRecorder = CommitRecorder.noop
  ): DataStore =
    new InMemoryDataStore(recorder)

  def inMemorySearchable(
    recorder: CommitRecorder = CommitRecorder.noop
  ): SearchableDataStore =
    new InMemorySearchableDataStore(recorder)

  private final class NoopDataStore(
    recorder: CommitRecorder
  ) extends DataStore {
    def isAccept(cid: CollectionId): Boolean = true

    def create(
      collection: CollectionId,
      id: EntryId,
      record: Record
    )(using ctx: ExecutionContext): Consequence[Unit] = Consequence.unit

    def load(
      collection: CollectionId,
      id: EntryId
    )(using ctx: ExecutionContext): Consequence[Option[Record]] =
      Consequence(None)

    def save(
      collection: CollectionId,
      id: EntryId,
      record: Record
    )(using ctx: ExecutionContext): Consequence[Unit] = Consequence.unit

    def update(
      collection: CollectionId,
      id: EntryId,
      changes: Record
    )(using ctx: ExecutionContext): Consequence[Unit] = Consequence.unit

    def delete(
      collection: CollectionId,
      id: EntryId
    )(using ctx: ExecutionContext): Consequence[Unit] = Consequence.unit

    def prepare(tx: TransactionContext): PrepareResult =
      record_prepare(recorder)

    def commit(tx: TransactionContext): Unit =
      record_commit(recorder)

    def abort(tx: TransactionContext): Unit =
      record_abort(recorder)
  }

  class InMemoryDataStore(
    recorder: CommitRecorder
  ) extends DataStore
      with EntityVersionedMutationDataStore
      with EntityCreateDataStore
      with EntityConditionalUpdateDataStore {
    def isAccept(cid: CollectionId): Boolean = true

    private var _collections: VectorMap[String, InMemoryDataStore.Collection] = VectorMap.empty

    override def entityMutationProviderCapabilities
        : EntityMutationProviderCapabilities =
      EntityMutationProviderCapabilities.guardedBaseline.copy(
        features =
          EntityMutationProviderCapabilities.guardedBaseline.features ++
            Set(
              EntityMutationProviderFeature.DirectAlwaysWrite,
              EntityMutationProviderFeature.OptimisticCompareAndSet,
              EntityMutationProviderFeature.OptimisticCompareAndDelete,
              EntityMutationProviderFeature.AuthoritativeDeleteResult,
              EntityMutationProviderFeature.AtomicCreate
            )
      )

    protected final def collection_key(collection: CollectionId): String =
      collection match {
        case CollectionId.Instance(name) =>
          s"instance:$name"
        case CollectionId.EntityStore(id) =>
          s"entity:${id.major}:${id.minor}:${id.name}"
      }

    protected def ensure_collection(collection: CollectionId): Consequence[InMemoryDataStore.Collection] =
      _collections.get(collection_key(collection)) match {
        case Some(c) =>
          Consequence.success(c)
        case None =>
          val c = new InMemoryDataStore.Collection(collection)
          _collections = _collections.updated(collection_key(collection), c)
          Consequence.success(c)
      }

    protected def take_collection(collection: CollectionId): Consequence[InMemoryDataStore.Collection] =
      _collections.get(collection_key(collection)) match {
        case Some(c) =>
          Consequence.success(c)
        case None =>
          Consequence.DataStoreNotFound(collection.print)
      }

    def create(
      collection: CollectionId,
      id: EntryId,
      record: Record
    )(using ctx: ExecutionContext): Consequence[Unit] =
      synchronized {
        ensure_collection(collection).flatMap(_.create(id, record))
      }

    def load(
      collection: CollectionId,
      id: EntryId
    )(using ctx: ExecutionContext): Consequence[Option[Record]] =
      synchronized {
        _collections.get(collection_key(collection)) match {
          case Some(c) => c.load(id)
          case None => Consequence.success(None)
        }
      }

    def save(
      collection: CollectionId,
      id: EntryId,
      record: Record
    )(using ctx: ExecutionContext): Consequence[Unit] =
      synchronized {
        ensure_collection(collection).flatMap(_.save(id, record))
      }

    def update(
      collection: CollectionId,
      id: EntryId,
      changes: Record
    )(using ctx: ExecutionContext): Consequence[Unit] =
      synchronized {
        take_collection(collection).flatMap(_.update(id, changes))
      }

    def delete(
      collection: CollectionId,
      id: EntryId
    )(using ctx: ExecutionContext): Consequence[Unit] =
      synchronized {
        take_collection(collection).flatMap(_.delete(id))
      }

    override def createEntity(plan: EntityCreatePlan)(using ctx: ExecutionContext): Consequence[EntityCreateResult] =
      synchronized {
        Consequence {
          for {
            _ <- EntityCreateSupport.validate(plan)
            _ <- EntityCreateSupport.requireCapabilities(entityMutationProviderCapabilities, plan.sideEffects.nonEmpty)
            _ <- EntityCreateSupport.validateTargets(plan, collection_key)
            rootkey = collection_key(plan.collection)
            _ <- if (_collections.get(rootkey).exists(_._entries_snapshot.contains(plan.entryId.print)))
              Consequence.DataStoreDuplicate(plan.entryId.print) else Consequence.unit
            collectionids = plan.sideEffects.map(_.collection).prepended(plan.collection)
              .map(collection => collection_key(collection) -> collection).toMap
            initial = collectionids.keys.map(key => key -> _collections.get(key)
              .map(_._entries_snapshot).getOrElse(VectorMap.empty[String, Record])).toMap
            staged <- plan.sideEffects.foldLeft(Consequence.success(initial)) { (result, effect) =>
              result.flatMap { states =>
                create_EntityCheckpoint(plan, EntityCreateCheckpoint.BeforeSideWrite(effect)).flatMap { _ =>
                  val key = collection_key(effect.collection)
                  val entries = states(key)
                  val next = effect match {
                    case _: EntityVersionedSideEffect.Create =>
                      EntityCreateSupport.unsupportedSideEffect
                    case EntityVersionedSideEffect.Save(_, entry, record) =>
                      Consequence.success(entries.updated(entry.print, InMemoryDataStore._normalize_record(EntityCreateSupport.withIdentity(record, entry))))
                    case EntityVersionedSideEffect.Delete(_, entry) => Consequence.success(entries.removed(entry.print))
                  }
                  next.map(values => states.updated(key, values))
                }
              }
            }
            _ <- create_EntityCheckpoint(plan, EntityCreateCheckpoint.BeforeRootWrite)
            record = InMemoryDataStore._normalize_record(EntityCreateSupport.withIdentity(plan.record, plan.entryId))
            rooted = staged.updated(rootkey, staged(rootkey).updated(plan.entryId.print, record))
            admitted <- EntityCreateSupport.validateResult(plan, EntityCreateResult(rooted(rootkey)(plan.entryId.print)))
            nextcollections = rooted.foldLeft(_collections) { case (result, (key, entries)) =>
              val collection = new InMemoryDataStore.Collection(collectionids(key))
              collection._replace_entries(entries)
              result.updated(key, collection)
            }
            _ <- create_EntityCheckpoint(plan, EntityCreateCheckpoint.BeforePublish)
          } yield {
            _collections = nextcollections
            admitted
          }
        }.flatMap(identity).recoverWithReplacingConclusion(EntityVersionedMutationFailure.normalizeProvider)
      }

    protected def create_EntityCheckpoint(plan: EntityCreatePlan, checkpoint: EntityCreateCheckpoint): Consequence[Unit] =
      Consequence.unit

    override def mutateEntityDirect(
      plan: EntityDirectMutationPlan
    )(using
      ctx: ExecutionContext
    ): Consequence[EntityMutationProviderResult] =
      synchronized {
        for {
          _ <- EntityNativeMutationSupport.validate(plan)
          rootcollection <- take_collection(plan.collection)
          rootkey <- rootcollection._entry_key(plan.entryId)
          existing <- rootcollection
            ._entries_snapshot
            .get(rootkey)
            .map(Consequence.success)
            .getOrElse(Consequence.DataStoreNotFound(plan.entryId.print))
          _ <- EntityNativeMutationSupport.admitExisting(
            plan.entryId,
            existing,
            plan.exclusionGuards
          )
          actual <-
            EntityVersionedMutationSupport.revision(
              existing,
              plan.revisionField
            )
          nextrevision <- actual.nextC
          updated =
            InMemoryDataStore._normalize_record(
              EntityNativeMutationSupport.updatedRecord(
                existing,
                plan.revisionField,
                plan.changes,
                nextrevision
              )
            )
        } yield {
          rootcollection._replace_entries(
            rootcollection._entries_snapshot.updated(rootkey, updated)
          )
          EntityNativeMutationSupport.applied(
            updated,
            plan.readbackRequirement
          )
        }
      }

    override def compareAndSetEntity(
      plan: EntityCompareAndSetMutationPlan
    )(using
      ctx: ExecutionContext
    ): Consequence[EntityMutationProviderResult] =
      synchronized {
        for {
          _ <- EntityNativeMutationSupport.validate(plan)
          rootcollection <- take_collection(plan.collection)
          rootkey <- rootcollection._entry_key(plan.entryId)
          existing <- rootcollection
            ._entries_snapshot
            .get(rootkey)
            .map(Consequence.success)
            .getOrElse(Consequence.DataStoreNotFound(plan.entryId.print))
          _ <- EntityNativeMutationSupport.admitExisting(
            plan.entryId,
            existing,
            plan.exclusionGuards
          )
          actual <-
            EntityVersionedMutationSupport.revision(
              existing,
              plan.revisionField
            )
          result <-
            if (actual != plan.expectedRevision)
              Consequence.success(
                EntityMutationProviderResult.Stale(
                  plan.expectedRevision,
                  actual
                )
              )
            else
              actual.nextC.map { nextrevision =>
                val updated =
                  InMemoryDataStore._normalize_record(
                    EntityNativeMutationSupport.updatedRecord(
                      existing,
                      plan.revisionField,
                      plan.changes,
                      nextrevision
                    )
                  )
                rootcollection._replace_entries(
                  rootcollection._entries_snapshot.updated(
                    rootkey,
                    updated
                  )
                )
                EntityNativeMutationSupport.applied(
                  updated,
                  plan.readbackRequirement
                )
              }
        } yield result
      }

    override def compareAndDeleteEntity(
      plan: EntityCompareAndDeletePlan
    )(using ctx: ExecutionContext): Consequence[EntityCompareAndDeleteResult] =
      synchronized {
        for {
          _ <- EntityObservedDeleteSupport.validate(plan)
          _ <- EntityObservedDeleteSupport.requireCapabilities(
            entityMutationProviderCapabilities,
            plan.sideEffects.nonEmpty
          )
          rootcollection <- take_collection(plan.collection)
          rootkey <- rootcollection._entry_key(plan.entryId)
          existing <- rootcollection._entries_snapshot.get(rootkey)
            .map(Consequence.success)
            .getOrElse(Consequence.DataStoreNotFound(plan.entryId.print))
          _ <- EntityNativeMutationSupport.admitExisting(
            plan.entryId, existing, plan.exclusionGuards
          )
          actual <- EntityVersionedMutationSupport.revision(existing, plan.revisionField)
          result <-
            if (actual != plan.expectedRevision)
              Consequence.success(EntityCompareAndDeleteResult.Stale(plan.expectedRevision, actual))
            else
              actual.nextC.flatMap(nextrevision =>
                _apply_observed_delete(plan, rootkey, existing, actual, nextrevision)
              )
        } yield result
      }

    def mutateVersionedEntity(
      plan: EntityVersionedMutationPlan
    )(using
      ctx: ExecutionContext
    ): Consequence[EntityVersionedMutationResult] =
      synchronized {
        for {
          _ <- EntityVersionedMutationSupport.validate(plan)
          rootcollection <- take_collection(plan.collection)
          rootkey <- rootcollection._entry_key(plan.entryId)
          existing <- rootcollection
            ._entries_snapshot
            .get(rootkey)
            .map(Consequence.success)
            .getOrElse(Consequence.DataStoreNotFound(plan.entryId.print))
          actual <-
            EntityVersionedMutationSupport.revision(
              existing,
              plan.revisionField
            )
          desired =
            InMemoryDataStore._normalize_record(
              EntityVersionedMutationSupport.desiredRecord(existing, plan)
            )
          result <-
            if (
              plan.preconditionPolicy ==
                org.goldenport.cncf.entity.RevisionPreconditionPolicy.ObservedRequired &&
              plan.expectedRevision.exists(_ != actual)
            )
              _stale_versioned_mutation(plan.expectedRevision, actual)
            else if (
              plan.writePolicy ==
                org.goldenport.cncf.entity.EntityWritePolicy.WriteIfChanged &&
              EntityVersionedMutationSupport.businessStateEquals(
                existing,
                desired,
                plan
              )
            )
              Consequence.success(
                EntityVersionedMutationResult.NoOp(existing)
              )
            else if (
              plan.concurrencyPolicy ==
                org.goldenport.cncf.entity.EntityConcurrencyPolicy.Optimistic &&
              plan.expectedRevision.exists(_ != actual)
            )
              _stale_versioned_mutation(plan.expectedRevision, actual)
            else
              actual.nextC.flatMap { nextrevision =>
                _apply_versioned_mutation(
                  plan,
                  rootkey,
                  existing,
                  nextrevision
                )
              }
        } yield result
      }

    def conditionalTransition(
      plan: DataStoreConditionalTransitionPlan
    )(using
      ctx: ExecutionContext
    ): Consequence[DataStoreConditionalTransitionResult] =
      synchronized {
        for {
          admitted <- EntityConditionalTransitionSupport.validate(plan)
          rootcollection <- take_collection(admitted.root.collection)
          rootkey <- rootcollection._entry_key(admitted.root.entryId)
          existing <- rootcollection
            ._entries_snapshot
            .get(rootkey)
            .map(Consequence.success)
            .getOrElse(
              Consequence.DataStoreNotFound(admitted.root.entryId.print)
            )
          matches <-
            EntityConditionalTransitionSupport.rootMatches(
              existing,
              admitted.root
            )
          result <-
            if (!matches)
              Consequence.success(
                DataStoreConditionalTransitionResult.NotMatched(existing)
              )
            else
              _apply_conditional_transition(
                admitted,
                rootkey,
                existing,
                Vector.empty
              )
        } yield result
      }

    /** Internal same-owner staging proof for S12. Cross-component admission
      * must be supplied by DataStoreSpace before this becomes a capability.
      */
    private[datastore] def conditionalMultiGuardSameOwner(
      plan: DataStoreConditionalMultiGuardPlan
    )(using
      ctx: ExecutionContext
    ): Consequence[DataStoreConditionalTransitionResult] =
      conditionalMultiGuardAcknowledgedSameOwner(plan).map {
        case DataStoreMultiGuardAcknowledgement.NotMatched(existing) =>
          DataStoreConditionalTransitionResult.NotMatched(existing)
        case DataStoreMultiGuardAcknowledgement.Committed(records) =>
          DataStoreConditionalTransitionResult.Transitioned(records(0).record, records(1).record)
      }

    /** Internal same-owner acknowledgement from staged native state, not a
      * read after publication. This does not opt the provider into host routes.
      */
    private[datastore] def conditionalMultiGuardAcknowledgedSameOwner(
      plan: DataStoreConditionalMultiGuardPlan
    )(using
      ctx: ExecutionContext
    ): Consequence[DataStoreMultiGuardAcknowledgement] =
      synchronized {
        for {
          admitted <- DataStoreConditionalMultiGuardPlan.validate(plan)
          _ <-
            if (admitted.additionalGuards.forall(_.componentOwner == admitted.scope.workflowOwner))
              Consequence.unit
            else
              Consequence.operationInvalid("entity-conditional-multi-guard")
          rootcollection <- take_collection(admitted.transition.root.collection)
          rootkey <- rootcollection._entry_key(admitted.transition.root.entryId)
          existing <- rootcollection
            ._entries_snapshot
            .get(rootkey)
            .map(Consequence.success)
            .getOrElse(Consequence.DataStoreNotFound(admitted.transition.root.entryId.print))
          matches <- EntityConditionalTransitionSupport.rootMatches(
            existing,
            admitted.transition.root
          )
          result <-
            if (!matches)
              Consequence.success(DataStoreMultiGuardAcknowledgement.NotMatched(existing))
            else
              _apply_conditional_transition_with_records(
                admitted.transition,
                rootkey,
                existing,
                admitted.additionalGuards
              ).map { case (_, records) => DataStoreMultiGuardAcknowledgement.Committed(records) }
        } yield result
      }

    protected def conditional_transition_checkpoint(
      checkpoint: DataStoreConditionalTransitionCheckpoint
    ): Consequence[Unit] =
      Consequence.unit

    protected def versioned_mutation_checkpoint(
      checkpoint: EntityVersionedMutationCheckpoint
    ): Consequence[Unit] =
      Consequence.unit

    def prepare(tx: TransactionContext): PrepareResult =
      record_prepare(recorder)

    def commit(tx: TransactionContext): Unit =
      record_commit(recorder)

    def abort(tx: TransactionContext): Unit =
      record_abort(recorder)

    private def _apply_observed_delete(
      plan: EntityCompareAndDeletePlan,
      rootkey: String,
      existing: Record,
      actual: EntityRevision,
      nextrevision: EntityRevision
    ): Consequence[EntityCompareAndDeleteResult] = {
      val collections = plan.sideEffects.map(_.collection).prepended(plan.collection).distinct
      val collectionids = collections.map(collection => collection_key(collection) -> collection).toMap
      val initialstates = collections.map { collection =>
        val key = collection_key(collection)
        key -> _collections.get(key).map(_._entries_snapshot).getOrElse(VectorMap.empty)
      }.toMap
      val rootcollectionkey = collection_key(plan.collection)
      val rootentries = plan.rootMutation match {
        case EntityDeleteRootMutation.Physical =>
          initialstates(rootcollectionkey).removed(rootkey)
        case EntityDeleteRootMutation.Logical(changes) =>
          initialstates(rootcollectionkey).updated(
            rootkey,
            InMemoryDataStore._normalize_record(
              EntityNativeMutationSupport.updatedRecord(existing, plan.revisionField, changes, nextrevision)
            )
          )
      }
      val rooted = initialstates.updated(rootcollectionkey, rootentries)
      for {
        _ <- versioned_mutation_checkpoint(EntityVersionedMutationCheckpoint.RootPrepared)
        prepared <- _apply_side_effects(plan.sideEffects, rooted)
        _ <- versioned_mutation_checkpoint(EntityVersionedMutationCheckpoint.SideEffectsPrepared)
        _ <- versioned_mutation_checkpoint(EntityVersionedMutationCheckpoint.BeforePublish)
      } yield {
        val nextcollections = prepared.foldLeft(_collections) {
          case (result, (key, entries)) =>
            val collection = new InMemoryDataStore.Collection(collectionids(key))
            collection._replace_entries(entries)
            result.updated(key, collection)
        }
        _collections = nextcollections
        EntityCompareAndDeleteResult.Deleted(actual)
      }
    }

    private def _apply_versioned_mutation(
      plan: EntityVersionedMutationPlan,
      rootkey: String,
      existing: Record,
      nextrevision: EntityRevision
    ): Consequence[EntityVersionedMutationResult] = {
      val rootcollectionkey = collection_key(plan.collection)
      val initialstates =
        plan.sideEffects
          .map(_.collection)
          .prepended(plan.collection)
          .distinct
          .map { collection =>
            val collectionkey = collection_key(collection)
            val entries =
              _collections
                .get(collectionkey)
                .map(_._entries_snapshot)
                .getOrElse(VectorMap.empty)
            collectionkey -> entries
          }
          .toMap
      val rootrecord =
        InMemoryDataStore._normalize_record(
          EntityVersionedMutationSupport.applyRootMutation(
            existing,
            plan,
            nextrevision
          )
        )
      val rooted =
        initialstates.updated(
          rootcollectionkey,
          initialstates(rootcollectionkey).updated(rootkey, rootrecord)
        )
      for {
        _ <- versioned_mutation_checkpoint(
          EntityVersionedMutationCheckpoint.RootPrepared
        )
        prepared <- _apply_side_effects(plan.sideEffects, rooted)
        _ <- versioned_mutation_checkpoint(
          EntityVersionedMutationCheckpoint.SideEffectsPrepared
        )
        _ <- versioned_mutation_checkpoint(
          EntityVersionedMutationCheckpoint.BeforePublish
        )
      } yield {
        val collectionids =
          plan.sideEffects
            .map(_.collection)
            .prepended(plan.collection)
            .map(collection => collection_key(collection) -> collection)
            .toMap
        val nextcollections =
          prepared.foldLeft(_collections) {
            case (z, (collectionkey, entries)) =>
              val collection =
                new InMemoryDataStore.Collection(
                  collectionids(collectionkey)
                )
              collection._replace_entries(entries)
              z.updated(collectionkey, collection)
          }
        _collections = nextcollections
        EntityVersionedMutationResult.Applied(rootrecord)
      }
    }

    private def _stale_versioned_mutation(
      expectedrevision: Option[EntityRevision],
      actualrevision: EntityRevision
    ): Consequence[EntityVersionedMutationResult] =
      expectedrevision
        .map(expected =>
          Consequence.success(
            EntityVersionedMutationResult.Stale(expected, actualrevision)
          )
        )
        .getOrElse(
          Consequence.configurationInvalid(
            "stale Entity mutation requires an expected revision"
          )
        )

    private def _apply_side_effects(
      effects: Vector[EntityVersionedSideEffect],
      initial: Map[String, VectorMap[String, Record]]
    ): Consequence[Map[String, VectorMap[String, Record]]] =
      effects.foldLeft(Consequence.success(initial)) { (z, effect) =>
        z.flatMap { states =>
          val collectionkey = collection_key(effect.collection)
          val entries = states.getOrElse(collectionkey, VectorMap.empty)
          effect match {
            case EntityVersionedSideEffect.Create(_, entryid, record) =>
              if (entries.contains(entryid.print))
                Consequence.DataStoreDuplicate(entryid.print)
              else
                Consequence.success(
                  states.updated(
                    collectionkey,
                    entries.updated(
                      entryid.print,
                      InMemoryDataStore._normalize_record(record)
                    )
                  )
                )
            case EntityVersionedSideEffect.Save(_, entryid, record) =>
              Consequence.success(
                states.updated(
                  collectionkey,
                  entries.updated(
                    entryid.print,
                    InMemoryDataStore._normalize_record(record)
                  )
                )
              )
            case EntityVersionedSideEffect.Delete(_, entryid) =>
              Consequence.success(
                states.updated(
                  collectionkey,
                  entries.removed(entryid.print)
                )
              )
          }
        }
      }

    private def _apply_conditional_transition(
      plan: DataStoreConditionalTransitionPlan,
      rootkey: String,
      existingroot: Record,
      additionalGuards: Vector[DataStoreConditionalRoot]
    ): Consequence[DataStoreConditionalTransitionResult] =
      _apply_conditional_transition_with_records(plan, rootkey, existingroot, additionalGuards).map(_._1)

    private def _apply_conditional_transition_with_records(
      plan: DataStoreConditionalTransitionPlan,
      rootkey: String,
      existingroot: Record,
      additionalGuards: Vector[DataStoreConditionalRoot]
    ): Consequence[(DataStoreConditionalTransitionResult, Vector[DataStoreMultiGuardRecord])] = {
      val collections =
        additionalGuards
          .map(_.collection)
          .appendedAll(plan.sideEffects.map(_.collection))
          .appended(plan.successor.collection)
          .prepended(plan.root.collection)
          .distinct
      val collectionids =
        collections.map(collection_key).zip(collections).toMap
      val initialstates =
        collections.map { collection =>
          val key = collection_key(collection)
          val entries =
            _collections
              .get(key)
              .map(_._entries_snapshot)
              .getOrElse(VectorMap.empty)
          key -> entries
        }.toMap
      for {
        _ <- conditional_transition_checkpoint(
          DataStoreConditionalTransitionCheckpoint.GuardAdmitted
        )
        successorprepared <-
          _prepare_conditional_successor(plan.successor, initialstates)
        (successorstates, successorrecord) = successorprepared
        _ <- conditional_transition_checkpoint(
          DataStoreConditionalTransitionCheckpoint.SuccessorPrepared
        )
        rootrecord =
          EntityConditionalTransitionSupport.applyRootChanges(
            existingroot,
            plan.root
          )
        rooted = {
          val collectionkey = collection_key(plan.root.collection)
          successorstates.updated(
            collectionkey,
            successorstates(collectionkey).updated(rootkey, rootrecord)
          )
        }
        _ <- conditional_transition_checkpoint(
          DataStoreConditionalTransitionCheckpoint.RootPrepared
        )
        guarded <- _prepare_additional_guards(additionalGuards, rooted)
        prepared <- _apply_side_effects(plan.sideEffects, guarded)
        // Capture exact native post-images before the publication checkpoint.
        // A failed checkpoint publishes neither the staged state nor an acknowledgement.
        records = (Vector(plan.root.collection -> plan.root.entryId,
          plan.successor.collection -> plan.successor.entryId) ++
          additionalGuards.map(root => root.collection -> root.entryId) ++
          plan.sideEffects.collect { case effect: EntityVersionedSideEffect.Create =>
            effect.collection -> effect.entryId
          }).map { case (collection, entryId) =>
            DataStoreMultiGuardRecord(collection, entryId,
              prepared(collection_key(collection))(entryId.print))
          }
        _ <- conditional_transition_checkpoint(
          DataStoreConditionalTransitionCheckpoint.BeforePublish
        )
      } yield {
        val nextcollections =
          prepared.foldLeft(_collections) {
            case (result, (collectionkey, entries)) =>
              val collection =
                new InMemoryDataStore.Collection(
                  collectionids(collectionkey)
                )
              collection._replace_entries(entries)
              result.updated(collectionkey, collection)
          }
        _collections = nextcollections
        (DataStoreConditionalTransitionResult.Transitioned(
          rootrecord,
          successorrecord
        ), records)
      }
    }

    private def _prepare_additional_guards(
      guards: Vector[DataStoreConditionalRoot],
      initial: Map[String, VectorMap[String, Record]]
    ): Consequence[Map[String, VectorMap[String, Record]]] =
      guards.foldLeft(Consequence.success(initial)) { (result, guard) =>
        result.flatMap { states =>
          val collectionkey = collection_key(guard.collection)
          val entries = states(collectionkey)
          val entrykey = guard.entryId.print
          entries.get(entrykey) match {
            case None => Consequence.DataStoreNotFound(entrykey)
            case Some(existing) =>
              EntityConditionalTransitionSupport.rootMatches(existing, guard).flatMap {
                case true =>
                  val updated = EntityConditionalTransitionSupport.applyRootChanges(existing, guard)
                  Consequence.success(states.updated(collectionkey, entries.updated(entrykey, updated)))
                case false =>
                  Consequence.operationConflict(
                    "entity-conditional-multi-guard",
                    Vector(
                      org.goldenport.observation.Descriptor.Facet.Reason("additional-guard-conflict"),
                      org.goldenport.observation.Descriptor.Facet.Policy("entity.conditional-multi-guard")
                    )
                  )
              }
          }
        }
      }

    private def _prepare_conditional_successor(
      successor: DataStoreConditionalSuccessor,
      initial: Map[String, VectorMap[String, Record]]
    ): Consequence[(Map[String, VectorMap[String, Record]], Record)] = {
      val collectionkey = collection_key(successor.collection)
      val entries = initial(collectionkey)
      val entrykey = successor.entryId.print
      successor match {
        case create: DataStoreConditionalSuccessor.Create =>
          if (entries.contains(entrykey))
            Consequence.operationConflict(
              "entity-conditional-transition",
              Vector(
                org.goldenport.observation.Descriptor.Facet.Reason(
                  "successor-collision"
                ),
                org.goldenport.observation.Descriptor.Facet.Policy(
                  "entity.conditional-transition.successor-create"
                )
              )
            )
          else
            Consequence.success(
              initial.updated(
                collectionkey,
                entries.updated(entrykey, create.record)
              ) -> create.record
            )
        case update: DataStoreConditionalSuccessor.Update =>
          entries.get(entrykey) match {
            case None => Consequence.DataStoreNotFound(update.entryId.print)
            case Some(record) =>
              EntityConditionalTransitionSupport.rootMatches(record, update.root).flatMap { matches =>
                if (matches) {
                  val next = EntityConditionalTransitionSupport.applyRootChanges(record, update.root)
                  Consequence.success(initial.updated(collectionkey, entries.updated(entrykey, next)) -> next)
                } else Consequence.operationConflict("entity-conditional-transition", Vector(
                  org.goldenport.observation.Descriptor.Facet.Reason("updated-successor-state-conflict"),
                  org.goldenport.observation.Descriptor.Facet.Policy("entity.conditional-transition.successor-update")))
              }
          }
        case bind: DataStoreConditionalSuccessor.Bind =>
          entries.get(entrykey) match {
            case None =>
              Consequence.DataStoreNotFound(bind.entryId.print)
            case Some(record) =>
              EntityVersionedMutationSupport
                .revision(record, bind.revisionField)
                .flatMap { actual =>
                  if (actual == bind.expectedRevision)
                    Consequence.success(initial -> record)
                  else
                    Consequence.operationConflict(
                      "entity-conditional-transition",
                      Vector(
                        org.goldenport.observation.Descriptor.Facet.Reason(
                          "bound-successor-revision-conflict"
                        ),
                        org.goldenport.observation.Descriptor.Facet.Policy(
                          "entity.conditional-transition.successor-bind"
                        )
                      )
                    )
                }
          }
      }
    }
  }
  object InMemoryDataStore {
    private[datastore] def _normalize_record(record: Record): Record =
      Record(record.fields.filterNot(_is_set_null_marker))

    private[datastore] def _is_set_null_marker(field: Field): Boolean =
      field.value.single match {
        case org.simplemodeling.model.directive.Update.SetNull => true
        case _ => false
      }

    class Collection(val id: CollectionId) {
      def collectionName = id.collectionName

      private var _entries: VectorMap[String, Record] = VectorMap.empty

      private[datastore] def _entries_snapshot: VectorMap[String, Record] =
        _entries

      private[datastore] def _replace_entries(
        entries: VectorMap[String, Record]
      ): Unit =
        _entries = entries

      private[datastore] def _entry_key(
        id: EntryId
      ): Consequence[String] =
        to_entry_key(id)

      protected def to_entry_key(p: EntryId): Consequence[String] =
        Consequence.success(p.print)

      def create(id: EntryId, record: Record)(using ctx: ExecutionContext): Consequence[Unit] =
        for {
          key <- to_entry_key(id)
          _ <- _check_duplicate(key)
          _ <- _create_entry(key, record)
        } yield {}

      private def _check_duplicate(key: String): Consequence[Unit] =
        if (_entries.contains(key))
          Consequence.DataStoreDuplicate(key)
        else
          Consequence.unit

      private def _create_entry(key: String, rec: Record): Consequence[Unit] =
        Consequence {
          _entries = _entries.updated(key, rec)
        }

      def load(id: EntryId): Consequence[Option[Record]] =
        to_entry_key(id).map(_entries.get)

      def save(id: EntryId, record: Record): Consequence[Unit] =
        to_entry_key(id).map { key =>
          _entries = _entries.updated(key, _normalize_record(record))
        }

      def update(id: EntryId, changes: Record): Consequence[Unit] = {
        for {
          key <- to_entry_key(id)
          _ <- {
            _entries.get(key) match {
              case Some(existing) => Consequence {
                val changedkeys = changes.fields.map(_.key).toSet
                val effectivechanges = _normalize_record(changes).fields
                val merged = Record(
                  existing.fields.filterNot(f => changedkeys.contains(f.key)) ++ effectivechanges
                )
                _entries = _entries.updated(key, merged)
              }
              case None =>
                Consequence.DataStoreNotFound(key)
            }
          }
        } yield ()
      }

      def delete(id: EntryId): Consequence[Unit] = {
        for {
          key <- to_entry_key(id)
        } yield _entries = _entries - key
      }

      def search(directive: QueryDirective): Consequence[SearchResult] = Consequence {
        val ordered = _entries.values.toVector
        val projected = directive.projection match {
          case QueryProjection.All =>
            ordered
          case QueryProjection.Fields(names) =>
            val keyset = names.toSet
            ordered.map(_.filterKeys(keyset))
        }
        val sorted = directive.order match {
          case QueryOrder.None =>
            projected
          case QueryOrder.By(field, OrderDirection.Asc) =>
            projected.sortBy(_.getString(field).getOrElse(""))
          case QueryOrder.By(field, OrderDirection.Desc) =>
            projected.sortBy(_.getString(field).getOrElse(""))(Ordering[String].reverse)
        }
        val offset = math.max(0, directive.offset)
        val window = sorted.drop(offset)
        directive.limit match {
          case QueryLimit.Unbounded =>
            SearchResult(window, ResultRange.Exact, None)
          case QueryLimit.Limit(n) =>
            SearchResult(window.take(n), ResultRange.Limited(n), None)
        }
      }
    }
  }

  final class InMemorySearchableDataStore(
    recorder: CommitRecorder
  ) extends InMemoryDataStore(recorder) with SearchableDataStore {
    // private var _entries: Map[UniversalId, Record] = Map.empty
    // private var _order: Vector[UniversalId] = Vector.empty

    // def create(id: UniversalId, record: Record): Unit = {
    //   if (_entries.contains(id)) {
    //     throw new IllegalStateException(s"record already exists: ${id}")
    //   }
    //   _entries = _entries.updated(id, record)
    //   _order = _order :+ id
    // }

    // def load(id: UniversalId): Option[Record] =
    //   _entries.get(id)

    // def store(id: UniversalId, record: Record): Unit = {
    //   val exists = _entries.contains(id)
    //   _entries = _entries.updated(id, record)
    //   if (!exists) {
    //     _order = _order :+ id
    //   }
    // }

    // def update(id: UniversalId, changes: Record): Unit = {
    //   _entries.get(id) match {
    //     case Some(existing) =>
    //       _entries = _entries.updated(id, existing ++ changes)
    //     case None =>
    //       throw new IllegalStateException(s"record not found: ${id}")
    //   }
    // }

    // def delete(id: UniversalId): Unit = {
    //   _entries = _entries - id
    //   _order = _order.filterNot(_ == id)
    // }

    def search(
      collection: CollectionId,
      directive: QueryDirective
    ): Consequence[SearchResult] =
      synchronized {
        ensure_collection(collection).flatMap(_.search(directive))
      }

    override def totalCountCapability(collection: CollectionId): TotalCountCapability =
      TotalCountCapability.Supported

  //   def prepare(tx: TransactionContext): PrepareResult = {
  //     recorder.record("DataStore.prepare")
  //     PrepareResult.Prepared
  //   }

  //   def commit(tx: TransactionContext): Unit =
  //     recorder.record("DataStore.commit")

  //   def abort(tx: TransactionContext): Unit =
  //     recorder.record("DataStore.abort")
  }
}

trait SearchableDataStore extends DataStore {
  def totalCountCapability(collection: DataStore.CollectionId): TotalCountCapability =
    TotalCountCapability.Unsupported

  def search(collection: DataStore.CollectionId, directive: QueryDirective): Consequence[SearchResult]

  def count(collection: DataStore.CollectionId, directive: QueryDirective): Consequence[Int] =
    search(collection, directive.copy(limit = QueryLimit.Unbounded)).map(_.records.size)
}

final case class QueryDirective(
  query: Query,
  projection: QueryProjection = QueryProjection.All,
  order: QueryOrder = QueryOrder.None,
  limit: QueryLimit = QueryLimit.Unbounded,
  offset: Int = 0
)

sealed trait Query
object Query {
  case object Empty extends Query
  final case class Expr(where: org.goldenport.cncf.directive.Query.Expr) extends Query
}

sealed trait QueryProjection
object QueryProjection {
  case object All extends QueryProjection
  final case class Fields(names: Vector[String]) extends QueryProjection
}

sealed trait QueryOrder
object QueryOrder {
  case object None extends QueryOrder
  final case class By(field: String, direction: OrderDirection) extends QueryOrder
}

sealed trait OrderDirection
object OrderDirection {
  case object Asc extends OrderDirection
  case object Desc extends OrderDirection
}

sealed trait QueryLimit
object QueryLimit {
  case object Unbounded extends QueryLimit
  final case class Limit(value: Int) extends QueryLimit
}

enum TotalCountCapability {
  case Supported
  case Unsupported
  case Expensive

  def supportsTotalCount: Boolean =
    this == Supported
}

final case class SearchResult(
  records: Vector[Record],
  range: ResultRange,
  cursor: Option[Cursor] = None
)

sealed trait ResultRange
object ResultRange {
  case object Exact extends ResultRange
  final case class Limited(limit: Int) extends ResultRange
}

final case class Cursor(value: String)
