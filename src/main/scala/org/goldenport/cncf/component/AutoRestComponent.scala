package org.goldenport.cncf.component

import org.goldenport.protocol.spec as spec

/*
 * Auto-generated REST facade component (compile-only scaffolding).
 *
 * This component only exposes a generated ServiceDefinitionGroup.
 * HTTP execution/wiring is intentionally out of scope for this phase.
 *
 * @since   Feb.  7, 2026
 * @version Feb.  7, 2026
 * @author  ASAMI, Tomoharu
 */
abstract class AutoRestComponent extends RestComponent {
  protected def service_definition_Group: spec.ServiceDefinitionGroup =
    serviceDefinitionGroup

  // Retain the abstract contract of previously generated subclasses.
  protected def serviceDefinitionGroup: spec.ServiceDefinitionGroup
}
