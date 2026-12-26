package org.goldenport.cncf.workflow

import org.goldenport.cncf.subsystem.Subsystem
import org.goldenport.cncf.testutil.TestComponentFactory

/*
 * @since   May.  4, 2026
 * @version Aug.  4, 2026
 * @author  ASAMI, Tomoharu
 */
trait WorkflowEngineTestFixture {
  protected final def with_workflow_subsystem[A](
    name: String
  )(body: Subsystem => A): A =
    TestComponentFactory.withAdmittedEmptySubsystem(name)(body)
}
