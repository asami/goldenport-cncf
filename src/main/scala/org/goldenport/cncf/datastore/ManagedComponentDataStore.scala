package org.goldenport.cncf.datastore

import org.goldenport.Consequence
import org.goldenport.cncf.context.ExecutionContext
import org.goldenport.cncf.datastore.sql.SqlDataStore
import org.goldenport.cncf.subsystem.Subsystem

/** A component's preflighted configuration for one managed named store.
  * Each operation borrows the store on the thread performing the work.
  *
  * @since   Dec.  3, 2026
  * @version Dec.  3, 2026
  */
final class ManagedComponentDataStore private[cncf] (
  subsystem: Subsystem,
  environment: ComponentDataStore.Environment,
  request: ComponentDataStore.Request
) {
  private[cncf] def probeC(): Consequence[ManagedComponentDataStore] =
    subsystem.withManagedNamedDataStoreC(environment, request) {
      case store: SqlDataStore => store._probe_connection_c().map(_ => this)
      case _ => Consequence.dataStoreUnavailable("Managed named datastore has no SQL connection")
    }

  /** Run synchronous storage work in the borrowed context. Enter this method
    * inside any worker Callable. The context and its entity loaders are local
    * to the callback and must not be retained for deferred work.
    */
  def useC[A](context: ExecutionContext)(operation: ExecutionContext => Consequence[A]): Consequence[A] =
    subsystem.withManagedNamedDataStoreC(environment, request) { store =>
      ExecutionContext.withManagedDataStoreC(context, store)(operation)
    }
}
