package com.itland.governance.domain.request;

/** What the client asked for: apply the manifest, or plan and report without executing or opening approvals. */
public enum RequestMode {
  APPLY,
  DRY_RUN
}
