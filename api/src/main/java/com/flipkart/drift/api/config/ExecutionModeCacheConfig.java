package com.flipkart.drift.api.config;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.Getter;
import lombok.Setter;

import javax.validation.constraints.Min;

/**
 * Cache for the execution mode derived from a workflow DSL on {@code POST /v3/workflow/start}.
 * Keyed by HBase row key ({@code <workflowId>_<version>}); a cache miss costs a single HBase read.
 * <p>
 * Invalidation: publish (version + LATEST), markActive (ACTIVE) and SNAPSHOT update evict the affected
 * entries on the API pod that served that request. Other API pods have no update event, so for alias
 * versions (LATEST/ACTIVE/SNAPSHOT) they may use the previous mode for up to {@code ttlMinutes}.
 * Numbered versions are immutable and never go stale.
 */
@Getter
@Setter
@JsonIgnoreProperties(ignoreUnknown = true)
public class ExecutionModeCacheConfig {
    /** Expire entries this many minutes after load; upper bound on alias staleness on API pods that did not serve the publish. */
    @Min(1)
    private long ttlMinutes = 60;
    @Min(1)
    private long maxEntries = 1000;
}
