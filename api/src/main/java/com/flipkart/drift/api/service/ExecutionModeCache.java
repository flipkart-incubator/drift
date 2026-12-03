package com.flipkart.drift.api.service;

import com.flipkart.drift.api.config.DriftConfiguration;
import com.flipkart.drift.api.config.ExecutionModeCacheConfig;
import com.flipkart.drift.commons.model.node.Workflow;
import com.flipkart.drift.persistence.dao.ConnectionType;
import com.flipkart.drift.persistence.dao.WorkflowDefinitionDao;
import com.flipkart.drift.persistence.entity.WorkflowHB;
import com.flipkart.drift.sdk.model.enums.WorkflowExecutionMode;
import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import com.google.inject.Inject;
import com.google.inject.Singleton;
import lombok.extern.slf4j.Slf4j;

import java.util.Optional;
import java.util.concurrent.TimeUnit;

import static com.flipkart.drift.commons.utils.Utility.generateRowKey;
import static com.flipkart.drift.commons.utils.Utility.parseVersion;

/**
 * Execution mode forced by a PARALLEL workflow DSL (empty for non-parallel), keyed by HBase row key
 * ({@code <id>_<version>}). A miss costs one HBase read with no node-definition enrichment.
 * Singleton so the publish/activate/update paths can invalidate the entries the start path reads.
 */
@Slf4j
@Singleton
public class ExecutionModeCache {

    private final WorkflowDefinitionDao workflowDefinitionDao;
    private final Cache<String, Optional<WorkflowExecutionMode>> cache;

    @Inject
    public ExecutionModeCache(WorkflowDefinitionDao workflowDefinitionDao, DriftConfiguration driftConfiguration) {
        this.workflowDefinitionDao = workflowDefinitionDao;
        ExecutionModeCacheConfig config = driftConfiguration.getExecutionModeCacheConfig() != null
                ? driftConfiguration.getExecutionModeCacheConfig() : new ExecutionModeCacheConfig();
        this.cache = CacheBuilder.newBuilder()
                .expireAfterWrite(config.getTtlMinutes(), TimeUnit.MINUTES)
                .maximumSize(config.getMaxEntries())
                .build();
    }

    public Optional<WorkflowExecutionMode> getParallelMode(String workflowId, String version) {
        try {
            String rowKey = generateRowKey(workflowId, parseVersion(version));
            return cache.get(rowKey, () -> load(rowKey));
        } catch (Exception e) {
            log.warn("Could not pre-load workflow DSL for execution mode: {}", e.getMessage());
            return Optional.empty();
        }
    }

    public void invalidate(String rowKey) {
        cache.invalidate(rowKey);
    }

    private Optional<WorkflowExecutionMode> load(String rowKey) throws Exception {
        WorkflowHB workflowHB = workflowDefinitionDao.get(rowKey, ConnectionType.HOT);
        if (workflowHB == null || workflowHB.getWorkflowData() == null) {
            // Not cached: thrown out of the loader so a later publish is picked up on the next start
            throw new IllegalStateException("Workflow not found: " + rowKey);
        }
        Workflow workflow = workflowHB.getWorkflowData();
        if (!workflow.isParallel()) {
            return Optional.empty();
        }
        return Optional.of(workflow.getWorkflowExecutionMode() != null
                ? workflow.getWorkflowExecutionMode()
                : WorkflowExecutionMode.ASYNC);
    }
}
