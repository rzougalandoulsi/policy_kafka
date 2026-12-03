package com.itland.governance.domain.approval;

/** Projection of an approval case. SUPERSEDED: the target it was opened for was replaced before anyone decided. */
public enum ApprovalStatus { PENDING, APPROVED, REJECTED, EXPIRED, CANCELLED, SUPERSEDED }
