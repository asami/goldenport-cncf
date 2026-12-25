package org.goldenport.cncf.operation

import org.goldenport.cncf.component.{Component, ComponentDescriptor}
import org.goldenport.cncf.entity.runtime.{EntityMemoryPolicy, EntityRuntimeDescriptor, PartitionStrategy}
import org.goldenport.schema.*
import org.goldenport.value.BaseContent
import org.scalatest.GivenWhenThen
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import org.simplemodeling.model.datatype.EntityCollectionId

/*
 * @since   Dec. 25, 2026
 * @version Dec. 25, 2026
 * @author  ASAMI, Tomoharu
 */
final class OperationConfidentialitySpec extends AnyWordSpec with Matchers with GivenWhenThen {
  import DataConfidentiality.*

  "Operation confidentiality" should {
    "include the attributes of every Entity of the component for a failure" in {
      Given("two Entities that declare a class in the column, in the web column and with another spelling")
      val component = new Component() {
        override def componentDescriptors: Vector[ComponentDescriptor] = Vector(ComponentDescriptor(
          componentName = Some("loan"),
          entityRuntimeDescriptors = Vector(
            _entity("applicant", _column("income", Personal), _column("title", Public),
              _column("memo", Public, web = Sensitive), _column("postal_code", Public)),
            _entity("address", _column("title", Internal), _column("postalCode", Personal))
          )))
      }

      When("the confidentiality for a failure is resolved")
      val fields = OperationConfidentiality.withEntities(component, Map("income" -> Public, "amount" -> Secret))

      Then("the stricter declaration of a name wins, and the Operation fields remain")
      fields shouldBe Map("income" -> Personal, "title" -> Internal, "memo" -> Sensitive,
        "postal_code" -> Personal, "postalCode" -> Personal, "amount" -> Secret)
    }
  }

  private def _column(name: String, confidentiality: DataConfidentiality, web: DataConfidentiality = Public): Column =
    Column(BaseContent.simple(name), ValueDomain(XString, Multiplicity.One),
      web = WebColumn(confidentiality = web), confidentiality = confidentiality)

  private def _entity(name: String, columns: Column*): EntityRuntimeDescriptor =
    EntityRuntimeDescriptor(
      entityName = name,
      collectionId = EntityCollectionId("sys", "sys", name),
      memoryPolicy = EntityMemoryPolicy.LoadToMemory,
      partitionStrategy = PartitionStrategy.byOrganizationMonthUTC,
      maxPartitions = 4,
      maxEntitiesPerPartition = 100,
      schema = Some(Schema(columns.toVector))
    )
}
