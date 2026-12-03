package com.flipkart.drift.api.config;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.Getter;
import lombok.Setter;

import javax.validation.constraints.Min;

/**
 * Cache for the execution mode derived from a workflow DSL on {@code POST /v3/workflow/start}.
 * Keyed by {@code workflowId:version}; a cache miss costs a single HBase read.
 */
@Getter
@Setter
@JsonIgnoreProperties(ignoreUnknown = true)
public class ExecutionModeCacheConfig {
    /** Expire entries this many minutes after load; bounds staleness for LATEST/ACTIVE after a publish. */
    @Min(1)
    private long ttlMinutes = 60;
    @Min(1)
    private long maxEntries = 1000;
}
