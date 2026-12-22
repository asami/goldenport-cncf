package org.goldenport.cncf.subsystem

import org.goldenport.Consequence
import org.goldenport.cncf.component.ComponentEventDomain
import org.goldenport.cncf.cli.RunMode
import org.goldenport.cncf.context.{ExecutionContext, ScopeContext}
import org.goldenport.cncf.datastore.{ComponentDataStore, ComponentRecordStorageDeclaration}
import org.goldenport.cncf.event.{EventCursorRecordV1, EventPersistencePolicy, EventStorePersistenceDeclaration}
import org.goldenport.cncf.path.AliasResolver
import org.goldenport.configuration.ResolvedConfiguration

/** Trusted host construction, not a Workflow Operation or sender override.
  * The returned host owns one fixed EventStore policy and storage declaration.
  * Neither raw datastore views nor claim tokens escape this boundary.
  * @since   Oct.  1, 2026
  * @version Oct. 27, 2026
  */
final class SubsystemEventStoreBootstrap private (
  val subsystem: Subsystem,
  ownsNode: Boolean
) {
  /** Explicit full first installation of the captured EventStore infrastructure.
    * Creates empty event/index tables and the genuine initial cursor together.
    * Existing installations are refused; normal reopen never calls this method.
    */
  def initializeStorageC()(using context: ExecutionContext): Consequence[EventCursorRecordV1] =
    subsystem._initialize_event_storage_c(ComponentDataStore.Environment(
      context.runtime.resolvedParameters, Some(subsystem.configuration)))

  /** Explicit first-install operation. It never resets an existing cursor;
    * restart opens the existing host without invoking initialization again.
    */
  def initializeCursorC()(using context: ExecutionContext): Consequence[EventCursorRecordV1] =
    subsystem.initializeEventCursorC(ComponentDataStore.Environment(
      context.runtime.resolvedParameters, Some(subsystem.configuration)))

  /** Infrastructure only; no event-writing capability is returned. */
  def initializeComponentDomainC(owner: org.goldenport.cncf.component.ComponentInstanceId)
    (using context: ExecutionContext): Consequence[EventCursorRecordV1] =
    subsystem.componentEventDomainStorageC(owner, install = true)

  def reopenComponentDomainC(owner: org.goldenport.cncf.component.ComponentInstanceId)
    (using context: ExecutionContext): Consequence[EventCursorRecordV1] =
    subsystem.componentEventDomainStorageC(owner, install = false)

  /** Logical cleanup always runs; only a node created by this host is closed.
    * A node supplied by the enclosing runtime retains its original owner.
    */
  def shutdownC(): Consequence[Unit] =
    if (ownsNode) Consequence(Subsystem.shutdownOwned(subsystem))
    else subsystem.shutdownC().map(_ => ())
}

object SubsystemEventStoreBootstrap {
  /** Captures declarations only; no stream capability is issued by construction. */
  def createC(
    policy: EventPersistencePolicy, declaration: EventStorePersistenceDeclaration,
    scope: ScopeContext, configuration: ResolvedConfiguration,
    mode: Option[RunMode], aliases: AliasResolver,
    recordStorage: Option[ComponentRecordStorageDeclaration], domains: Vector[ComponentEventDomain]
  ): Consequence[SubsystemEventStoreBootstrap] =
    _createC(policy, declaration, scope, configuration, mode, aliases, recordStorage, domains)

  /** Explicit host-owned record authority; preserves the original createC ABI.
    * Capture is pure and never performs first installation or actor admission.
    */
  def createC(
    policy: EventPersistencePolicy, declaration: EventStorePersistenceDeclaration,
    scope: ScopeContext, configuration: ResolvedConfiguration,
    mode: Option[RunMode], aliases: AliasResolver,
    recordStorage: ComponentRecordStorageDeclaration
  ): Consequence[SubsystemEventStoreBootstrap] =
    _createC(policy, declaration, scope, configuration, mode, aliases, Some(recordStorage))

  /** Reuses canonical descriptor/component selection and node ownership.
    * Configuration is host-owned; semantic workers never call this factory.
    * Creating a declaration alone still grants no runtime storage access.
    */
  def createC(
    policy: EventPersistencePolicy,
    declaration: EventStorePersistenceDeclaration,
    scope: ScopeContext,
    configuration: ResolvedConfiguration,
    mode: Option[RunMode] = None,
    aliases: AliasResolver = AliasResolver.empty
  ): Consequence[SubsystemEventStoreBootstrap] =
    _createC(policy, declaration, scope, configuration, mode, aliases, None)

  private def _createC(
    policy: EventPersistencePolicy, declaration: EventStorePersistenceDeclaration,
    scope: ScopeContext, configuration: ResolvedConfiguration,
    mode: Option[RunMode], aliases: AliasResolver,
    records: Option[ComponentRecordStorageDeclaration],
    domains: Vector[ComponentEventDomain] = Vector.empty
  ): Consequence[SubsystemEventStoreBootstrap] =
    if (policy == null || declaration == null || scope == null || configuration == null ||
        mode == null || aliases == null)
      Consequence.configurationInvalid("EventStore host bootstrap requires policy, declaration and canonical host inputs")
    else SubsystemStoragePlan.createC(policy, declaration, records, domains).flatMap { plan =>
      Consequence {
        val ownsNode = SystemNodeConstruction.current.isEmpty
        plan.withConstruction {
          new SubsystemEventStoreBootstrap(DefaultSubsystemFactory.defaultWithScope(
            scope, mode, configuration, aliases), ownsNode)
        }
      }
    }
}
