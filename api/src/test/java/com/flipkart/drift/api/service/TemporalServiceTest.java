package com.flipkart.drift.api.service;

import com.codahale.metrics.MetricRegistry;
import com.flipkart.drift.api.config.DriftConfiguration;
import com.flipkart.drift.api.config.IdempotencyConfig;
import com.flipkart.drift.api.filters.RequestThreadContext;
import com.flipkart.drift.persistence.dao.ConnectionType;
import com.flipkart.drift.persistence.dao.WorkflowDefinitionDao;
import com.flipkart.drift.persistence.entity.WorkflowHB;
import com.flipkart.drift.api.service.idempotency.IdempotencyMetrics;
import com.flipkart.drift.commons.model.enums.ExecutionType;
import com.flipkart.drift.commons.model.node.Workflow;
import com.flipkart.drift.commons.model.temporal.WorkflowState;
import com.flipkart.drift.api.service.utils.Utility;
import com.flipkart.drift.sdk.model.enums.WorkflowExecutionMode;
import com.flipkart.drift.sdk.model.enums.WorkflowStatus;
import com.flipkart.drift.sdk.model.request.WorkflowResumeRequest;
import com.flipkart.drift.sdk.model.request.WorkflowStartRequest;
import com.flipkart.drift.sdk.model.response.WorkflowResponse;
import com.flipkart.drift.workflows.GenericWorkflow;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.temporal.api.common.v1.WorkflowExecution;
import io.temporal.api.enums.v1.WorkflowExecutionStatus;
import io.temporal.api.enums.v1.WorkflowIdReusePolicy;
import io.temporal.api.workflow.v1.WorkflowExecutionInfo;
import io.temporal.api.workflowservice.v1.DescribeWorkflowExecutionResponse;
import io.temporal.api.workflowservice.v1.GetSystemInfoResponse;
import io.temporal.api.workflowservice.v1.WorkflowServiceGrpc;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowClientOptions;
import io.temporal.client.WorkflowExecutionAlreadyStarted;
import io.temporal.client.WorkflowOptions;
import io.temporal.serviceclient.RpcRetryOptions;
import io.temporal.serviceclient.WorkflowServiceStubs;
import io.temporal.serviceclient.WorkflowServiceStubsOptions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Mocks only the Temporal client (system boundary, per TEST.md) via reflection field
 * injection -- TemporalService's constructor builds its WorkflowClient internally rather
 * than accepting one, so a mock is swapped in post-construction rather than via DI. This
 * avoids a larger constructor-injection refactor outside subtask-6's declared scope while
 * still keeping the mock at the correct boundary (RequestThreadContext is NOT mocked).
 */
class TemporalServiceTest {

    private TemporalService temporalService;
    private WorkflowClient mockClient;
    private RedisPubSubService redisPubSubService;
    private WorkflowDefinitionDao workflowDefinitionDao;
    private ExecutionModeCache executionModeCache;
    private DriftConfiguration configuration;

    @BeforeEach
    void setUp() throws Exception {
        configuration = new DriftConfiguration();
        configuration.setTemporalFrontEnd("localhost:7233");
        configuration.setTemporalTaskQueue("test-queue");
        IdempotencyConfig idempotencyConfig = new IdempotencyConfig();
        configuration.setIdempotencyConfig(idempotencyConfig);

        redisPubSubService = mock(RedisPubSubService.class);
        Utility utility = new Utility();
        IdempotencyMetrics idempotencyMetrics = new IdempotencyMetrics(new MetricRegistry());

        workflowDefinitionDao = mock(WorkflowDefinitionDao.class);
        executionModeCache = new ExecutionModeCache(workflowDefinitionDao, configuration);
        temporalService = new TemporalService(redisPubSubService, configuration, utility, idempotencyMetrics,
                executionModeCache);

        mockClient = mock(WorkflowClient.class);
        Field clientField = TemporalService.class.getDeclaredField("client");
        clientField.setAccessible(true);
        clientField.set(temporalService, mockClient);

        RequestThreadContext.get().clear();
    }

    @AfterEach
    void tearDown() {
        RequestThreadContext.remove();
    }

    private WorkflowState stateFor(String workflowId) {
        WorkflowState state = new WorkflowState();
        state.setWorkflowId(workflowId);
        state.setDisposition("SUCCESS");
        return state;
    }

    @Test
    void nonIdempotentRequestUsesTerminateIfRunningReusePolicy() {
        GenericWorkflow workflowStub = mock(GenericWorkflow.class);
        when(mockClient.newWorkflowStub(org.mockito.ArgumentMatchers.eq(GenericWorkflow.class),
                any(WorkflowOptions.class))).thenAnswer(invocation -> {
            WorkflowOptions options = invocation.getArgument(1);
            assertEquals(WorkflowIdReusePolicy.WORKFLOW_ID_REUSE_POLICY_TERMINATE_IF_RUNNING,
                    options.getWorkflowIdReusePolicy());
            return workflowStub;
        });
        when(workflowStub.getWorkflowState()).thenReturn(stateFor("WF-legacy-1"));

        WorkflowStartRequest request = new WorkflowStartRequest();
        request.setWorkflowId("WF-legacy-1");

        WorkflowResponse response = temporalService.executeWorkflow(request);

        assertEquals("WF-legacy-1", response.getWorkflowId());
        assertFalse(RequestThreadContext.get().isResolvedFromExistingWorkflow());
    }

    @Test
    void workflowExecutionTimeoutAppliedOnlyWhenPositive() {
        assertEquals(Duration.ofMinutes(1440), startAndCaptureOptions(1440L).getWorkflowExecutionTimeout());
        assertNull(startAndCaptureOptions(0L).getWorkflowExecutionTimeout());
        assertNull(startAndCaptureOptions(null).getWorkflowExecutionTimeout());
    }

    private WorkflowOptions startAndCaptureOptions(Long timeoutMinutes) {
        configuration.setWorkflowExecutionTimeoutMinutes(timeoutMinutes);
        AtomicReference<WorkflowOptions> captured = new AtomicReference<>();
        GenericWorkflow workflowStub = mock(GenericWorkflow.class);
        when(mockClient.newWorkflowStub(org.mockito.ArgumentMatchers.eq(GenericWorkflow.class),
                any(WorkflowOptions.class))).thenAnswer(invocation -> {
            captured.set(invocation.getArgument(1));
            return workflowStub;
        });
        when(workflowStub.getWorkflowState()).thenReturn(stateFor("WF-timeout-1"));

        WorkflowStartRequest request = new WorkflowStartRequest();
        request.setWorkflowId("WF-timeout-1");
        temporalService.executeWorkflow(request);
        return captured.get();
    }

    @Test
    void idempotentRequestUsesAllowDuplicateFailedOnlyReusePolicy() {
        RequestThreadContext.get().setResolvedWorkflowId("WF-tenant1-client1-abc");
        RequestThreadContext.get().setTenant("tenant1");
        RequestThreadContext.get().setClientId("client1");

        GenericWorkflow workflowStub = mock(GenericWorkflow.class);
        when(mockClient.newWorkflowStub(org.mockito.ArgumentMatchers.eq(GenericWorkflow.class),
                any(WorkflowOptions.class))).thenAnswer(invocation -> {
            WorkflowOptions options = invocation.getArgument(1);
            assertEquals(WorkflowIdReusePolicy.WORKFLOW_ID_REUSE_POLICY_ALLOW_DUPLICATE_FAILED_ONLY,
                    options.getWorkflowIdReusePolicy());
            return workflowStub;
        });
        when(workflowStub.getWorkflowState()).thenReturn(stateFor("WF-tenant1-client1-abc"));

        WorkflowStartRequest request = new WorkflowStartRequest();
        request.setWorkflowId("WF-tenant1-client1-abc");

        WorkflowResponse response = temporalService.executeWorkflow(request);

        assertEquals("WF-tenant1-client1-abc", response.getWorkflowId());
    }

    @Test
    void alreadyStartedTranslatesToExistingStateFetch() {
        RequestThreadContext.get().setResolvedWorkflowId("WF-tenant1-client1-dup");
        RequestThreadContext.get().setTenant("tenant1");
        RequestThreadContext.get().setClientId("client1");

        WorkflowExecution execution = WorkflowExecution.newBuilder().setWorkflowId("WF-tenant1-client1-dup").build();
        WorkflowExecutionAlreadyStarted alreadyStarted =
                new WorkflowExecutionAlreadyStarted(execution, "GenericWorkflow", null);

        GenericWorkflow startingStub = mock(GenericWorkflow.class);
        GenericWorkflow existingStub = mock(GenericWorkflow.class);

        when(mockClient.newWorkflowStub(org.mockito.ArgumentMatchers.eq(GenericWorkflow.class),
                any(WorkflowOptions.class))).thenReturn(startingStub);
        when(mockClient.newWorkflowStub(GenericWorkflow.class, "WF-tenant1-client1-dup")).thenReturn(existingStub);
        when(existingStub.getWorkflowState()).thenReturn(stateFor("WF-tenant1-client1-dup"));

        doThrowFromSubscribeAndExecute(alreadyStarted);

        WorkflowStartRequest request = new WorkflowStartRequest();
        request.setWorkflowId("WF-tenant1-client1-dup");

        WorkflowResponse response = temporalService.executeWorkflow(request);

        assertEquals("WF-tenant1-client1-dup", response.getWorkflowId());
        assertTrue(RequestThreadContext.get().isResolvedFromExistingWorkflow());
    }

    @Test
    void asyncAlreadyStartedResolvesViaDescribeWithoutQuery() {
        RequestThreadContext.get().setResolvedWorkflowId("WF-tenant1-client1-async");
        GenericWorkflow startingStub = mock(GenericWorkflow.class);
        WorkflowStartRequest request = asyncRequest("WF-tenant1-client1-async");
        org.mockito.Mockito.doThrow(alreadyStarted("WF-tenant1-client1-async")).when(startingStub).startWorkflow(request);
        when(mockClient.newWorkflowStub(org.mockito.ArgumentMatchers.eq(GenericWorkflow.class),
                any(WorkflowOptions.class))).thenReturn(startingStub);
        when(mockDescribe().describeWorkflowExecution(any())).thenReturn(DescribeWorkflowExecutionResponse.newBuilder()
                .setWorkflowExecutionInfo(WorkflowExecutionInfo.newBuilder()
                        .setStatus(WorkflowExecutionStatus.WORKFLOW_EXECUTION_STATUS_COMPLETED))
                .build());

        WorkflowResponse response = temporalService.executeWorkflow(request);

        assertEquals("WF-tenant1-client1-async", response.getWorkflowId());
        assertEquals(WorkflowStatus.COMPLETED, response.getWorkflowStatus());
        assertTrue(RequestThreadContext.get().isResolvedFromExistingWorkflow());
        verify(mockClient, never()).newWorkflowStub(GenericWorkflow.class, "WF-tenant1-client1-async");
    }

    @Test
    void asyncAlreadyStartedWithPurgedHistoryRetriesStart() {
        RequestThreadContext.get().setResolvedWorkflowId("WF-tenant1-client1-purged");
        GenericWorkflow startingStub = mock(GenericWorkflow.class);
        WorkflowStartRequest request = asyncRequest("WF-tenant1-client1-purged");
        org.mockito.Mockito.doThrow(alreadyStarted("WF-tenant1-client1-purged")).doNothing()
                .when(startingStub).startWorkflow(request);
        when(mockClient.newWorkflowStub(org.mockito.ArgumentMatchers.eq(GenericWorkflow.class),
                any(WorkflowOptions.class))).thenReturn(startingStub);
        WorkflowServiceGrpc.WorkflowServiceBlockingStub describeStub = mockDescribe();
        when(describeStub.describeWorkflowExecution(any())).thenThrow(new StatusRuntimeException(Status.NOT_FOUND));

        WorkflowResponse response = temporalService.executeWorkflow(request);

        assertEquals(WorkflowStatus.RUNNING, response.getWorkflowStatus());
        assertFalse(RequestThreadContext.get().isResolvedFromExistingWorkflow());
        verify(describeStub, times(1)).describeWorkflowExecution(any());
        verify(startingStub, times(2)).startWorkflow(request);
    }

    @Test
    void asyncAlreadyStartedRetriesTransientDescribeFailure() {
        RequestThreadContext.get().setResolvedWorkflowId("WF-tenant1-client1-flaky");
        GenericWorkflow startingStub = mock(GenericWorkflow.class);
        WorkflowStartRequest request = asyncRequest("WF-tenant1-client1-flaky");
        org.mockito.Mockito.doThrow(alreadyStarted("WF-tenant1-client1-flaky")).when(startingStub).startWorkflow(request);
        when(mockClient.newWorkflowStub(org.mockito.ArgumentMatchers.eq(GenericWorkflow.class),
                any(WorkflowOptions.class))).thenReturn(startingStub);
        WorkflowServiceGrpc.WorkflowServiceBlockingStub describeStub = mockDescribe();
        when(describeStub.describeWorkflowExecution(any()))
                .thenThrow(new StatusRuntimeException(Status.UNAVAILABLE))
                .thenReturn(DescribeWorkflowExecutionResponse.newBuilder()
                        .setWorkflowExecutionInfo(WorkflowExecutionInfo.newBuilder()
                                .setStatus(WorkflowExecutionStatus.WORKFLOW_EXECUTION_STATUS_RUNNING))
                        .build());

        WorkflowResponse response = temporalService.executeWorkflow(request);

        assertEquals(WorkflowStatus.RUNNING, response.getWorkflowStatus());
        assertTrue(RequestThreadContext.get().isResolvedFromExistingWorkflow());
        verify(describeStub, times(2)).describeWorkflowExecution(any());
        verify(startingStub, times(1)).startWorkflow(request);
    }

    @Test
    void asyncAlreadyStartedPersistentDescribeFailureDoesNotRestart() {
        configuration.setIdempotentDescribeMaxAttempts(3);
        RequestThreadContext.get().setResolvedWorkflowId("WF-tenant1-client1-down");
        GenericWorkflow startingStub = mock(GenericWorkflow.class);
        WorkflowStartRequest request = asyncRequest("WF-tenant1-client1-down");
        org.mockito.Mockito.doThrow(alreadyStarted("WF-tenant1-client1-down")).when(startingStub).startWorkflow(request);
        when(mockClient.newWorkflowStub(org.mockito.ArgumentMatchers.eq(GenericWorkflow.class),
                any(WorkflowOptions.class))).thenReturn(startingStub);
        WorkflowServiceGrpc.WorkflowServiceBlockingStub describeStub = mockDescribe();
        when(describeStub.describeWorkflowExecution(any())).thenThrow(new StatusRuntimeException(Status.UNAVAILABLE));

        StatusRuntimeException thrown = org.junit.jupiter.api.Assertions.assertThrows(StatusRuntimeException.class,
                () -> temporalService.executeWorkflow(request));

        assertEquals(Status.Code.UNAVAILABLE, thrown.getStatus().getCode());
        verify(describeStub, times(3)).describeWorkflowExecution(any());
        verify(startingStub, times(1)).startWorkflow(request);
    }

    private WorkflowStartRequest asyncRequest(String workflowId) {
        RequestThreadContext.get().setTenant("tenant1");
        RequestThreadContext.get().setClientId("client1");
        WorkflowStartRequest request = new WorkflowStartRequest();
        request.setWorkflowId(workflowId);
        request.setWorkflowExecutionMode(WorkflowExecutionMode.ASYNC);
        return request;
    }

    private WorkflowExecutionAlreadyStarted alreadyStarted(String workflowId) {
        return new WorkflowExecutionAlreadyStarted(
                WorkflowExecution.newBuilder().setWorkflowId(workflowId).build(), "GenericWorkflow", null);
    }

    private WorkflowServiceGrpc.WorkflowServiceBlockingStub mockDescribe() {
        WorkflowServiceStubs serviceStubs = mock(WorkflowServiceStubs.class);
        WorkflowServiceGrpc.WorkflowServiceBlockingStub blockingStub = mock(WorkflowServiceGrpc.WorkflowServiceBlockingStub.class);
        when(mockClient.getOptions()).thenReturn(WorkflowClientOptions.newBuilder().validateAndBuildWithDefaults());
        when(mockClient.getWorkflowServiceStubs()).thenReturn(serviceStubs);
        when(serviceStubs.blockingStub()).thenReturn(blockingStub);
        when(serviceStubs.getServerCapabilities()).thenReturn(GetSystemInfoResponse.Capabilities::getDefaultInstance);
        // 1ms backoff keeps the retry tests fast; production uses the stubs' configured intervals
        when(serviceStubs.getOptions()).thenReturn(WorkflowServiceStubsOptions.newBuilder()
                .setRpcRetryOptions(RpcRetryOptions.newBuilder()
                        .setInitialInterval(Duration.ofMillis(1))
                        .setCongestionInitialInterval(Duration.ofMillis(1))
                        .validateBuildWithDefaults())
                .validateAndBuildWithDefaults());
        return blockingStub;
    }

    @Test
    void parallelDslModeIsCachedWithSingleHBaseRead() throws Exception {
        when(workflowDefinitionDao.get("rtd_v2_workflow_14", ConnectionType.HOT)).thenReturn(workflowHB(ExecutionType.PARALLEL));
        GenericWorkflow workflowStub = mock(GenericWorkflow.class);
        when(mockClient.newWorkflowStub(org.mockito.ArgumentMatchers.eq(GenericWorkflow.class),
                any(WorkflowOptions.class))).thenReturn(workflowStub);

        for (int i = 0; i < 2; i++) {
            WorkflowResponse response = temporalService.executeWorkflow(startRequest("WF-parallel-" + i, "14"));
            assertEquals(WorkflowStatus.RUNNING, response.getWorkflowStatus());
        }

        verify(workflowDefinitionDao, times(1)).get(any(String.class), any(ConnectionType.class));
        verify(workflowStub, never()).getWorkflowState();
    }

    @Test
    void invalidatedAliasEntryReloadsDefinition() throws Exception {
        when(workflowDefinitionDao.get("rtd_v2_workflow_LATEST", ConnectionType.HOT))
                .thenReturn(workflowHB(ExecutionType.PARALLEL), workflowHB(null));
        GenericWorkflow workflowStub = mock(GenericWorkflow.class);
        when(mockClient.newWorkflowStub(org.mockito.ArgumentMatchers.eq(GenericWorkflow.class),
                any(WorkflowOptions.class))).thenReturn(workflowStub);
        when(workflowStub.getWorkflowState()).thenReturn(stateFor("WF-alias-2"));

        WorkflowStartRequest first = startRequest("WF-alias-1", "LATEST");
        temporalService.executeWorkflow(first);
        assertEquals(WorkflowExecutionMode.ASYNC, first.getWorkflowExecutionMode());

        executionModeCache.invalidate("rtd_v2_workflow_LATEST");

        WorkflowStartRequest second = startRequest("WF-alias-2", "LATEST");
        temporalService.executeWorkflow(second);
        assertEquals(WorkflowExecutionMode.SYNC, second.getWorkflowExecutionMode());
        verify(workflowDefinitionDao, times(2)).get("rtd_v2_workflow_LATEST", ConnectionType.HOT);
    }

    @Test
    void loadOverlappingAnInvalidationIsNotCached() throws Exception {
        // First read returns the pre-update SNAPSHOT, and the update's invalidation lands mid-read
        when(workflowDefinitionDao.get("rtd_v2_workflow_SNAPSHOT", ConnectionType.HOT))
                .thenAnswer(invocation -> {
                    executionModeCache.invalidate("rtd_v2_workflow_SNAPSHOT");
                    return workflowHB(null);
                })
                .thenReturn(workflowHB(ExecutionType.PARALLEL));

        assertEquals(Optional.of(WorkflowExecutionMode.ASYNC),
                executionModeCache.getParallelMode("rtd_v2_workflow", "SNAPSHOT"));
        assertEquals(Optional.of(WorkflowExecutionMode.ASYNC),
                executionModeCache.getParallelMode("rtd_v2_workflow", "SNAPSHOT"));
        verify(workflowDefinitionDao, times(2)).get("rtd_v2_workflow_SNAPSHOT", ConnectionType.HOT);
    }

    private WorkflowStartRequest startRequest(String workflowId, String version) {
        WorkflowStartRequest request = new WorkflowStartRequest();
        request.setWorkflowId(workflowId);
        request.setParams(new HashMap<>(Map.of("workflowId", "rtd_v2_workflow", "version", version)));
        return request;
    }

    private WorkflowHB workflowHB(ExecutionType executionType) {
        Workflow workflow = new Workflow();
        workflow.setExecutionType(executionType);
        WorkflowHB workflowHB = new WorkflowHB();
        workflowHB.setWorkflowData(workflow);
        return workflowHB;
    }

    @Test
    void persistedParallelSyncModeWinsOverRequestAsync() throws Exception {
        GenericWorkflow workflowStub = mock(GenericWorkflow.class);
        when(mockClient.newWorkflowStub(GenericWorkflow.class, "WF-resume-1")).thenReturn(workflowStub);
        WorkflowState state = stateFor("WF-resume-1");
        state.setExecutionType(ExecutionType.PARALLEL);
        state.setWorkflowExecutionMode(WorkflowExecutionMode.SYNC);
        when(workflowStub.getWorkflowState()).thenReturn(state);

        WorkflowResumeRequest request = new WorkflowResumeRequest();
        request.setWorkflowId("WF-resume-1");
        request.setWorkflowExecutionMode(WorkflowExecutionMode.ASYNC);
        temporalService.resumeWorkflow(request);

        // SYNC path: the signal goes through the Redis subscription, not a direct signal
        verify(redisPubSubService).subscribeAndExecute(org.mockito.ArgumentMatchers.eq("WF-resume-1"), any(),
                org.mockito.ArgumentMatchers.eq(TemporalService.RESUME));
        verify(workflowStub, never()).resumeWorkflow(request);
    }

    @SuppressWarnings("unchecked")
    private void doThrowFromSubscribeAndExecute(Exception toThrow) {
        try {
            org.mockito.Mockito.doAnswer(invocation -> {
                throw toThrow;
            }).when(redisPubSubService).subscribeAndExecute(any(), any(), any());
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }
}
