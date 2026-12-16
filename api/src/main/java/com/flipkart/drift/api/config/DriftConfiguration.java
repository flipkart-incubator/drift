package com.flipkart.drift.api.config;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.flipkart.drift.persistence.bootstrap.CacheMaxEntriesConfig;
import com.flipkart.drift.persistence.bootstrap.HbaseNamespaceConfig;
import com.flipkart.drift.persistence.bootstrap.StaticCacheRefreshConfig;
import io.dropwizard.Configuration;
import lombok.Getter;
import lombok.Setter;

import javax.validation.Valid;
import javax.validation.constraints.Min;
import javax.validation.constraints.NotNull;

@Getter
@Setter
@JsonIgnoreProperties(ignoreUnknown = true)
public class DriftConfiguration extends Configuration {
    @NotNull
    private RedisConfiguration redisConfiguration;
    @Valid
    private IdempotencyConfig idempotencyConfig;
    @Valid
    private ExecutionModeCacheConfig executionModeCacheConfig = new ExecutionModeCacheConfig();
    @NotNull
    private ExecutorServiceConfig cacheRefreshExecutorServiceConfig;
    @NotNull
    private StaticCacheRefreshConfig staticCacheRefreshConfig;
    @NotNull
    private CacheMaxEntriesConfig cacheMaxEntriesConfig;
    
    private HbaseNamespaceConfig hbaseNamespaceConfig;
    @NotNull
    private String hbasePropertiesPath;
    @NotNull
    private String temporalFrontEnd;
    @NotNull
    private String temporalTaskQueue;
    /** Workflow execution timeout in minutes; null or <= 0 means no timeout (runs until completed/terminated). */
    private Long workflowExecutionTimeoutMinutes;
    /** Max describe attempts (incl. the first) when resolving an idempotent ASYNC duplicate start. */
    @Min(1)
    private int idempotentDescribeMaxAttempts = 4;
    @NotNull
    private String hadoopUserName;
    @NotNull
    private String hadoopLoginUser;

    /** Config for DNS-fanout cache invalidation to worker pods (used when redisEnabled=false). */
    private WorkerInvalidationConfig workerInvalidationConfig;
}

