package org.goldenport.cncf.datastore

import org.goldenport.Consequence

/** Facts for one optimistic transition. This value alone grants no authority:
  * the host must bind its owner, domain and epoch to the admitted provider.
  * Request bytes must be canonicalized before framework-generated fields are added.
  */
private[cncf] final case class ComponentMutationIdentity private (
  owner: String,
  domain: String,
  epoch: String,
  entityId: String,
  operation: String,
  expectedRevision: Long,
  requestKey: String
)

private[cncf] object ComponentMutationIdentity {
  def createC(owner: String, domain: String, epoch: String, entityId: String,
    operation: String, expectedRevision: Long, requestKey: String): Consequence[ComponentMutationIdentity] = {
    val parts = Vector(owner, domain, epoch, entityId, operation)
    if (parts.exists(x => x == null || x.isEmpty || x != x.trim || x.length > 1024) ||
        expectedRevision <= 0L || requestKey == null || !requestKey.matches("[A-Za-z0-9._-]{1,128}"))
      Consequence.configurationInvalid("A component mutation requires canonical identity facts, a positive expected revision and a stable request key")
    else
      Consequence.success(ComponentMutationIdentity(owner, domain, epoch, entityId, operation, expectedRevision, requestKey))
  }
}

/** Retained facts distinguish a replay from conflicting reuse of an identity.
  * Canonicalization and authentication remain responsibilities of the caller.
  */
private[cncf] final case class ComponentMutationRequestFacts private (
  subject: String,
  canonicalPatch: Vector[Byte]
)

private[cncf] object ComponentMutationRequestFacts {
  def fromArgumentsC(subject: String, arguments: ComponentMutationArguments.Value): Consequence[ComponentMutationRequestFacts] =
    ComponentMutationArguments.canonicalC(arguments).flatMap(bytes => createC(subject, bytes))

  def createC(subject: String, canonicalPatch: Vector[Byte]): Consequence[ComponentMutationRequestFacts] =
    if (subject == null || subject.isEmpty || subject != subject.trim || subject.length > 1024 ||
        canonicalPatch == null || canonicalPatch.isEmpty)
      Consequence.configurationInvalid("A component mutation requires an authenticated subject and canonical patch")
    else
      Consequence.success(ComponentMutationRequestFacts(subject, canonicalPatch))
}
