package org.goldenport.cncf.subsystem

import org.goldenport.Consequence
import org.goldenport.cncf.component.ComponentEventDomain
import org.goldenport.cncf.datastore.{ComponentRecordStorageDeclaration, DataStore}
import org.goldenport.cncf.event.{EventPersistencePolicy, EventStore, EventStorePersistenceDeclaration}

/** Validated host data, not source admission or a runtime capability.
  * Validation acquires no resources; only trusted assembly enters its scope.
  * @since   Oct.  2, 2026
  *  version Oct.  8, 2026
  * @version Dec. 26, 2026
  */
private[cncf] final class SubsystemStoragePlan private (
  val eventService: Option[SubsystemStoragePlan.EventService],
  val records: Option[ComponentRecordStorageDeclaration],
  val domains: Vector[ComponentEventDomain]
) {
  def withConstruction[A](assemble: => A): A = {
    def _assemble_domains_ : A = ComponentEventDomainConstruction.withDomains(domains)(assemble)
    def _capture_ : A = eventService match {
      case Some(service) => EventStoreConstruction.withService(EventStore.inMemory(service.policy)) {
        EventStorePersistenceConstruction.withDeclaration(service.persistence)(_assemble_domains_)
      }
      case None => _assemble_domains_
    }
    records match {
      case Some(declaration) => ComponentRecordStorageConstruction.withDeclaration(declaration)(_capture_)
      case None => _capture_
    }
  }
}

private[cncf] object SubsystemStoragePlan {
  val MAX_COMPONENT_DOMAINS = 32
  final case class EventService(policy: EventPersistencePolicy, persistence: EventStorePersistenceDeclaration)

  def createC(policy: EventPersistencePolicy, persistence: EventStorePersistenceDeclaration,
    records: Option[ComponentRecordStorageDeclaration],
    domains: Vector[ComponentEventDomain] = Vector.empty): Consequence[SubsystemStoragePlan] =
    if (policy == null || persistence == null)
      Consequence.configurationInvalid("Host storage plan requires policy and explicit storage declarations")
    else _create_c(Some(EventService(policy, persistence)), records, domains)

  def forComponentDomainsC(domains: Vector[ComponentEventDomain]): Consequence[SubsystemStoragePlan] =
    if (domains == null || domains.isEmpty)
      Consequence.configurationInvalid("Component storage plan requires at least one domain")
    else _create_c(None, None, domains)

  private def _create_c(service: Option[EventService], records: Option[ComponentRecordStorageDeclaration],
    domains: Vector[ComponentEventDomain]): Consequence[SubsystemStoragePlan] =
    if (records == null || records.exists(_ == null) ||
        domains == null || domains.size > MAX_COMPONENT_DOMAINS || domains.exists(_ == null))
      Consequence.configurationInvalid("Host storage plan requires bounded, valid declarations")
    else {
      val legacy = service.toVector.flatMap { value =>
        val p = value.persistence
        Vector(p.cursorCollection, p.eventCollection, p.deliveryIndexCollection) ++
          p.workflowGrants.flatMap(g => Vector(g.rootCollection, g.continuationCollection))
      }
      val streams = domains.flatMap(d => Vector(d.cursorCollection, d.eventCollection,
        d.deliveryIndexCollection, d.receiptCollection))
      val owned = streams ++ domains.flatMap(_.roots.map(_.collection))
      val names = owned.map(_sqlite_table_key)
      val reserved = legacy.map(_sqlite_table_key).toSet
      val streamnames = streams.map(_sqlite_table_key).toSet
      val collision = names.distinct.size != names.size ||
        names.exists(reserved.contains) ||
        records.exists(_.grants.exists(g => streamnames.contains(_sqlite_table_key(g.collection)))) ||
        domains.map(_.owner).distinct.size != domains.size
      if (collision)
        Consequence.configurationInvalid("Component event domains collide with another domain or legacy storage")
      else {
        val validation = records.fold(Consequence.unit)(_.validateReservedC(legacy ++ streams))
        validation.map(_ => new SubsystemStoragePlan(service, records, domains))
      }
    }
  // SQLite compares ASCII identifier characters without regard to case.
  private def _sqlite_table_key(collection: DataStore.CollectionId): String =
    collection.collectionName.map(c => if (c >= 'A' && c <= 'Z') (c + ('a' - 'A')).toChar else c)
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
