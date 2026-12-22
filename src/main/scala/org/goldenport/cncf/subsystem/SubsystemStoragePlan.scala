package org.goldenport.cncf.subsystem

import org.goldenport.Consequence
import org.goldenport.cncf.component.ComponentEventDomain
import org.goldenport.cncf.datastore.ComponentRecordStorageDeclaration
import org.goldenport.cncf.event.{EventPersistencePolicy, EventStore, EventStorePersistenceDeclaration}

/** Validated host data, not source admission or a runtime capability.
  * Validation acquires no resources; only trusted assembly enters its scope.
  * @since   Oct.  2, 2026
  * @version Oct.  8, 2026
  */
private[cncf] final class SubsystemStoragePlan private (
  val policy: EventPersistencePolicy,
  val persistence: EventStorePersistenceDeclaration,
  val records: Option[ComponentRecordStorageDeclaration],
  val domains: Vector[ComponentEventDomain]
) {
  def withConstruction[A](assemble: => A): A = {
    def capture: A = EventStoreConstruction.withService(EventStore.inMemory(policy)) {
      EventStorePersistenceConstruction.withDeclaration(persistence) {
        ComponentEventDomainConstruction.withDomains(domains)(assemble)
      }
    }
    records match {
      case Some(declaration) => ComponentRecordStorageConstruction.withDeclaration(declaration)(capture)
      case None => capture
    }
  }
}

private[cncf] object SubsystemStoragePlan {
  def createC(policy: EventPersistencePolicy, persistence: EventStorePersistenceDeclaration,
    records: Option[ComponentRecordStorageDeclaration],
    domains: Vector[ComponentEventDomain] = Vector.empty): Consequence[SubsystemStoragePlan] =
    if (policy == null || persistence == null || records == null || records.exists(_ == null) ||
        domains == null || domains.exists(_ == null))
      Consequence.configurationInvalid("Host storage plan requires policy and explicit storage declarations")
    else {
      val legacy = Vector(persistence.cursorCollection, persistence.eventCollection, persistence.deliveryIndexCollection) ++
        persistence.workflowGrants.flatMap(g => Vector(g.rootCollection, g.continuationCollection))
      val streams = domains.flatMap(d => Vector(d.cursorCollection, d.eventCollection,
        d.deliveryIndexCollection, d.receiptCollection))
      val owned = streams ++ domains.flatMap(_.roots.map(_.collection))
      val names = owned.map(_.collectionName)
      val collision = names.distinct.size != names.size ||
        names.exists(legacy.map(_.collectionName).contains) ||
        records.exists(_.grants.exists(g => streams.exists(_.collectionName == g.collection.collectionName))) ||
        domains.map(_.owner).distinct.size != domains.size
      if (collision)
        Consequence.configurationInvalid("Component event domains collide with another domain or legacy storage")
      else {
        val validation = records.fold(Consequence.unit)(_.validateReservedC(legacy ++ streams))
        validation.map(_ => new SubsystemStoragePlan(policy, persistence, records, domains))
      }
    }
}

/** Construction data only; capturing it does not grant access to a stream. */
private[cncf] object ComponentEventDomainConstruction {
  private val _domains = new ThreadLocal[Vector[ComponentEventDomain]]()
  def current: Vector[ComponentEventDomain] = Option(_domains.get()).getOrElse(Vector.empty)
  def withDomains[A](domains: Vector[ComponentEventDomain])(body: => A): A = {
    val previous = Option(_domains.get())
    _domains.set(domains)
    try body
    finally previous match {
      case Some(value) => _domains.set(value)
      case None => _domains.remove()
    }
  }
}
