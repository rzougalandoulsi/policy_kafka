package governance.core.approvals

# An approval requirement is satisfied only by trusted evidence (supplied by Governance, never by the client) for the
# same requirement and version and the exact target, with enough distinct eligible approvers, and not yet expired.

now_ns := time.parse_rfc3339_ns(input.evaluation.time)

satisfied_by(r) := sort(cases)[0] if {
	cases := {ev.approvalCaseId | some ev in input.approvalEvidence; satisfies(ev, r)}
	count(cases) > 0
}

satisfies(ev, r) if {
	ev.requirementId == r.requirementId
	ev.requirementVersion == r.requirementVersion
	ev.target.kind == r.target.kind
	ev.target.manifestDigest == r.target.manifestDigest
	object.get(ev.target, "planDigest", null) == object.get(r.target, "planDigest", null)
	not expired(ev)
	voters := {sprintf("%s|%s", [a.issuer, a.subject]) |
		some a in ev.approvers
		eligible(a, r)
		may_vote(a, r)
	}
	count(voters) >= r.quorum
}

expired(ev) if {
	object.get(ev, "expiresAt", null) != null
	now_ns >= time.parse_rfc3339_ns(ev.expiresAt)
}

eligible(a, r) if {
	some g in object.get(a, "groups", [])
	g in r.eligibleGroups
}

may_vote(_, r) if r.requesterMayApprove == true

may_vote(a, r) if {
	r.requesterMayApprove == false
	a.subject != input.principal.subject
}
