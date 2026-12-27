package org.goldenport.cncf.component

import org.goldenport.Consequence
import org.goldenport.cncf.datastore.{ComponentDataStore, DataStore}
import org.goldenport.cncf.entity.{EntityRevisionBinding, EntityRevisionRepresentation}

/** Validated declaration only. It does not bind a provider or confer authority.
  * Host bootstrap must compare the actual owner, registered descriptors and
  * provider before exposing any collection using this declaration.
  */
final class ComponentEventDomain private (
  val owner: ComponentInstanceId,
  val storeName: String,
  val epoch: String,
  val roots: Vector[ComponentEventDomain.Root],
  val cursorCollection: DataStore.CollectionId,
  val eventCollection: DataStore.CollectionId,
  val deliveryIndexCollection: DataStore.CollectionId,
  val receiptCollection: DataStore.CollectionId
) {
  private[cncf] def infrastructureCollections: Vector[DataStore.CollectionId] =
    Vector(cursorCollection, eventCollection, deliveryIndexCollection, receiptCollection)

  /** Checks exact declaration against trusted bootstrap observations, not caller input. */
  private[cncf] def admitC(
    actualOwner: ComponentInstanceId,
    actualBindings: Map[DataStore.CollectionId, EntityRevisionBinding]
  ): Consequence[Unit] =
    if (actualOwner == null || actualOwner != owner || actualBindings == null ||
        actualBindings != roots.map(x => x.collection -> x.revisionBinding).toMap)
      Consequence.configurationInvalid("Component event domain does not match the registered owner and exact eligible roots")
    else Consequence.unit
}

object ComponentEventDomain {
  final case class Root(collection: DataStore.CollectionId, revisionBinding: EntityRevisionBinding)

  // SQLite identifier equivalence folds ASCII case only.
  private[cncf] def sqliteTableKey(collection: DataStore.CollectionId): String =
    collection.collectionName.map(c => if (c >= 'A' && c <= 'Z') (c + ('a' - 'A')).toChar else c)

  def createC(
    owner: ComponentInstanceId,
    storeName: String,
    epoch: String,
    roots: Vector[Root],
    cursorCollection: DataStore.CollectionId,
    eventCollection: DataStore.CollectionId,
    deliveryIndexCollection: DataStore.CollectionId,
    receiptCollection: DataStore.CollectionId
  ): Consequence[ComponentEventDomain] = {
    val stream = Vector(cursorCollection, eventCollection, deliveryIndexCollection, receiptCollection)
    val validRoots = roots != null && roots.nonEmpty && roots.size <= 64 &&
      roots.forall(x => x != null && _entityCollection(x.collection) &&
        x.revisionBinding != null && x.revisionBinding.representation == EntityRevisionRepresentation.Embedded)
    val validOwner = owner != null && storeName != null && storeName.nonEmpty &&
      ComponentDataStore.Request.forComponent(owner.componentId, storeName).normalizedName == storeName
    val validEpoch = epoch != null && epoch.nonEmpty && epoch == epoch.trim && epoch.length <= 128
    if (!validOwner || !validEpoch || !validRoots || !stream.forall(_entityCollection))
      Consequence.configurationInvalid("Component event domain requires an owner, canonical store and epoch, embedded roots and entity stream collections")
    else {
      val all = roots.map(_.collection) ++ stream
      // Distinct logical IDs alone are insufficient when physical names alias.
      if (all.distinct.size != all.size || all.map(_.collectionName).distinct.size != all.size)
        Consequence.configurationInvalid("Component event domain collections must have distinct physical names")
      else Consequence.success(new ComponentEventDomain(owner, storeName, epoch, roots,
        cursorCollection, eventCollection, deliveryIndexCollection, receiptCollection))
    }
  }

  private def _entityCollection(collection: DataStore.CollectionId): Boolean = collection match {
    case DataStore.CollectionId.EntityStore(id) if id != null =>
      val name = id.name
      name != null && name.nonEmpty && name == name.trim
    case _ => false
  }
}
