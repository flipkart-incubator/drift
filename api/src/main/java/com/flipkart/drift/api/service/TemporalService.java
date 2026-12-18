package com.flipkart.drift.api.service;

import com.flipkart.drift.api.config.DriftConfiguration;
import com.flipkart.drift.api.config.RedisConfiguration;
import com.flipkart.drift.api.exception.ApiException;
import com.flipkart.drift.api.filters.RequestThreadContext;
import com.flipkart.drift.api.service.idempotency.IdempotencyMetrics;
import com.flipkart.drift.api.service.utils.Utility;
import com.flipkart.drift.commons.model.enums.ExecutionType;
import com.flipkart.drift.commons.model.temporal.WorkflowState;
import com.flipkart.drift.sdk.model.enums.WorkflowExecutionMode;
import com.flipkart.drift.sdk.model.enums.WorkflowStatus;
import com.flipkart.drift.sdk.model.request.WorkflowResumeRequest;
import com.flipkart.drift.sdk.model.request.WorkflowStartRequest;
import com.flipkart.drift.sdk.model.request.WorkflowTerminateRequest;
import com.flipkart.drift.sdk.model.request.WorkflowUtilityRequest;
import com.flipkart.drift.sdk.model.response.View;
import com.flipkart.drift.sdk.model.response.WorkflowResponse;
import com.flipkart.drift.sdk.model.response.WorkflowUtilityResponse;
import com.flipkart.drift.workflows.GenericWorkflow;
import com.google.inject.Inject;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.temporal.api.common.v1.WorkflowExecution;
import io.temporal.api.enums.v1.WorkflowExecutionStatus;
import io.temporal.api.enums.v1.WorkflowIdReusePolicy;
import io.temporal.api.workflowservice.v1.DescribeWorkflowExecutionRequest;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowException;
import io.temporal.client.WorkflowExecutionAlreadyStarted;
import io.temporal.client.WorkflowNotFoundException;
import io.temporal.client.WorkflowOptions;
import io.temporal.client.WorkflowQueryException;
import io.temporal.client.WorkflowStub;
import io.temporal.internal.retryer.GrpcRetryer;
import io.temporal.serviceclient.RpcRetryOptions;
import io.temporal.serviceclient.WorkflowServiceStubs;
import io.temporal.serviceclient.WorkflowServiceStubsOptions;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;

import javax.ws.rs.core.Response;
import java.time.Duration;
import java.util.Optional;

import static com.flipkart.drift.commons.utils.Constants.Workflow.WORKFLOW_EXCEPTION;

@Slf4j
public class TemporalService {
    private final WorkflowServiceStubsOptions stubsOptions;
    private final WorkflowServiceStubs serviceStub;
    private final WorkflowClient client;
    private final RedisPubSubService redisPubSubService;
    public static final String START = "start";
    public static final String RESUME = "resume";
    private final Utility utility;
    private final DriftConfiguration driftConfiguration;
    private final IdempotencyMetrics idempotencyMetrics;
    private final ExecutionModeCache executionModeCache;

    private static final String WORKFLOW_ID_PARAM = "workflowId";
    private static final String VERSION_PARAM = "version";

    @Inject
    public TemporalService(RedisPubSubService redisPubSubService,
                           DriftConfiguration driftConfiguration,
                           Utility utility,
                           IdempotencyMetrics idempotencyMetrics,
                           ExecutionModeCache executionModeCache) {
        this.stubsOptions = WorkflowServiceStubsOptions
                .newBuilder()
                .setTarget(driftConfiguration.getTemporalFrontEnd())
                .build();
        this.serviceStub = WorkflowServiceStubs.newServiceStubs(stubsOptions);
        this.redisPubSubService = redisPubSubService;
        this.client = WorkflowClient.newInstance(serviceStub);
        this.utility = utility;
        this.driftConfiguration = driftConfiguration;
        this.idempotencyMetrics = idempotencyMetrics;
        this.executionModeCache = executionModeCache;
    }

    public WorkflowResponse startWorkflow(WorkflowStartRequest workflowStartRequest) {
        String resolvedWorkflowId = RequestThreadContext.get().getResolvedWorkflowId();
        if (StringUtils.isNotBlank(resolvedWorkflowId)) {
            workflowStartRequest.setWorkflowId(resolvedWorkflowId);
        } else if (workflowStartRequest.getWorkflowId() == null || workflowStartRequest.getWorkflowId().isBlank()) {
            workflowStartRequest.setWorkflowId(utility.generateWorkflowId(null, false));
        }
        workflowStartRequest.setThreadContext(RequestThreadContext.get().getLegacyThreadContext());
        log.debug("WfId={} startWorkflow requestedMode={} paramKeys={} resolvedWorkflowId={} tenant={} clientId={}",
                workflowStartRequest.getWorkflowId(), workflowStartRequest.getWorkflowExecutionMode(),
                workflowStartRequest.getParams() == null ? null : workflowStartRequest.getParams().keySet(),
                resolvedWorkflowId, RequestThreadContext.get().getTenant(), RequestThreadContext.get().getClientId());
        return executeWorkflow(workflowStartRequest);
    }

    public WorkflowResponse executeWorkflow(WorkflowStartRequest workflowStartRequest) {
        return executeWorkflow(workflowStartRequest, true);
    }

    private WorkflowResponse executeWorkflow(WorkflowStartRequest workflowStartRequest, boolean allowPurgeRetry) {
        String workflowId = workflowStartRequest.getWorkflowId();
        boolean idempotent = StringUtils.isNotBlank(RequestThreadContext.get().getResolvedWorkflowId());
        WorkflowIdReusePolicy reusePolicy = idempotent
                ? WorkflowIdReusePolicy.WORKFLOW_ID_REUSE_POLICY_ALLOW_DUPLICATE_FAILED_ONLY
                : WorkflowIdReusePolicy.WORKFLOW_ID_REUSE_POLICY_TERMINATE_IF_RUNNING;
        WorkflowExecutionMode executionMode = resolveStartExecutionMode(workflowStartRequest);
        workflowStartRequest.setWorkflowExecutionMode(executionMode);
        log.debug("WfId={} executing start idempotent={} executionMode={} reusePolicy={} taskQueue={} allowPurgeRetry={}",
                workflowId, idempotent, executionMode, reusePolicy, driftConfiguration.getTemporalTaskQueue(),
                allowPurgeRetry);
        long startedAt = System.currentTimeMillis();

        GenericWorkflow workflow;
        try {
            WorkflowOptions.Builder optionsBuilder = WorkflowOptions.newBuilder()
                    .setWorkflowId(workflowId)
                    .setTaskQueue(driftConfiguration.getTemporalTaskQueue())
                    .setWorkflowIdReusePolicy(reusePolicy);
            Long timeoutMinutes = driftConfiguration.getWorkflowExecutionTimeoutMinutes();
            if (timeoutMinutes != null && timeoutMinutes > 0) {
                optionsBuilder.setWorkflowExecutionTimeout(Duration.ofMinutes(timeoutMinutes));
            }
            workflow = client.newWorkflowStub(GenericWorkflow.class, optionsBuilder.build());

            if (executionMode == WorkflowExecutionMode.ASYNC) {
                WorkflowClient.start(workflow::startWorkflow, workflowStartRequest);
                log.debug("WfId={} temporal start accepted (ASYNC) durationMs={}", workflowId,
                        System.currentTimeMillis() - startedAt);
                if (idempotent) {
                    idempotencyMetrics.miss(RequestThreadContext.get().getTenant(), RequestThreadContext.get().getClientId());
                }
                return WorkflowResponse.builder()
                        .workflowId(workflowId)
                        .workflowStatus(WorkflowStatus.RUNNING)
                        .build();
            } else {
                // SYNC mode: block until workflow reaches a terminal state via Redis
                RedisConfiguration redisConfiguration = driftConfiguration.getRedisConfiguration();
                if (redisConfiguration != null && !redisConfiguration.isRedisEnabled()) {
                    throw new ApiException(Response.Status.BAD_REQUEST,
                            "SYNC execution mode requires Redis to be enabled. " +
                            "Set executionMode=ASYNC or enable Redis (redisEnabled=true).");
                }
                redisPubSubService.subscribeAndExecute(workflowId, () -> {
                    long startCallAt = System.currentTimeMillis();
                    WorkflowClient.start(workflow::startWorkflow, workflowStartRequest);
                    log.debug("WfId={} temporal start call returned (SYNC) durationMs={}", workflowId,
                            System.currentTimeMillis() - startCallAt);
                    return null;
                }, START);
                log.debug("WfId={} sync wait completed (start call plus the whole workflow run) totalMs={}", workflowId,
                        System.currentTimeMillis() - startedAt);
                if (idempotent) {
                    idempotencyMetrics.miss(RequestThreadContext.get().getTenant(), RequestThreadContext.get().getClientId());
                }
                return buildResponseAndReturn(workflow);
            }
        } catch (WorkflowExecutionAlreadyStarted e) {
          log.debug("WfId={} temporal reported workflow already started: {}", workflowId, e.getMessage());
          return resolveAlreadyStartedWorkflow(workflowStartRequest, executionMode, allowPurgeRetry);
        } catch (ApiException e) {
            throw e;
        } catch (WorkflowNotFoundException e) {
            throw new ApiException(Response.Status.NOT_FOUND, e.getCause() != null ? e.getCause().getMessage() : e.getMessage());
        } catch (WorkflowException e) {
            log.error(WORKFLOW_EXCEPTION, e.getMessage(), e);
            throw new ApiException(Response.Status.EXPECTATION_FAILED, e.getCause() != null ? e.getCause().getMessage() : e.getMessage());
        } catch (Exception e) {
            log.error("Unexpected error during workflow start: {}", e.getMessage(), e);
            throw new ApiException(Response.Status.INTERNAL_SERVER_ERROR, "Failed to start workflow: " + e.getMessage());
        }
    }

    private WorkflowResponse resolveAlreadyStartedWorkflow(WorkflowStartRequest workflowStartRequest,
                                                            WorkflowExecutionMode executionMode,
                                                            boolean allowPurgeRetry) {
        String workflowId = workflowStartRequest.getWorkflowId();
        String tenant = RequestThreadContext.get().getTenant();
        String clientId = RequestThreadContext.get().getClientId();
        log.info("Workflow already started for idempotent wfId={}", workflowId);
        idempotencyMetrics.alreadyStarted(tenant, clientId);
        try {
            // ASYNC callers only get workflowId + status on a fresh start, so report RUNNING without any
            // Temporal call; SYNC callers expect view/disposition, which only the getWorkflowState query provides.
            WorkflowResponse response = executionMode == WorkflowExecutionMode.ASYNC
                    ? WorkflowResponse.builder().workflowId(workflowId).workflowStatus(WorkflowStatus.RUNNING).build()
                    : buildResponseAndReturn(client.newWorkflowStub(GenericWorkflow.class, workflowId));
            RequestThreadContext.get().setResolvedFromExistingWorkflow(true);
            log.debug("WfId={} resolved from existing workflow status={}", workflowId, response.getWorkflowStatus());
            return response;
        } catch (WorkflowNotFoundException | WorkflowQueryException notFound) {
            log.debug("WfId={} existing workflow not queryable ({}), allowPurgeRetry={}", workflowId,
                    notFound.getMessage(), allowPurgeRetry);
            idempotencyMetrics.historyPurged(tenant, clientId);
            if (!allowPurgeRetry) {
                throw new ApiException(Response.Status.INTERNAL_SERVER_ERROR,
                        "Workflow " + workflowId + " could not be started or resolved after history-purge retry");
            }
            return executeWorkflow(workflowStartRequest, false);
        }
    }

    public WorkflowResponse resumeWorkflow(WorkflowResumeRequest workflowResumeRequest) {
        log.debug("WfId={} resumeWorkflow eventType={} requestedMode={} paramKeys={} viewResponsePresent={}",
                workflowResumeRequest.getWorkflowId(), workflowResumeRequest.getEventType(),
                workflowResumeRequest.getWorkflowExecutionMode(),
                workflowResumeRequest.getParams() == null ? null : workflowResumeRequest.getParams().keySet(),
                workflowResumeRequest.getViewResponse() != null);
        try {
            workflowResumeRequest.setThreadContext(RequestThreadContext.get().getLegacyThreadContext());
            GenericWorkflow workflow = client.newWorkflowStub(GenericWorkflow.class, workflowResumeRequest.getWorkflowId());

            // Request-level mode takes priority (external event callers set ASYNC here).
            // Falls back to the mode persisted when the workflow was started.
            WorkflowState currentState = workflow.getWorkflowState();
            WorkflowExecutionMode executionMode = resolveResumeExecutionMode(
                    workflowResumeRequest, currentState);
            log.debug("WfId={} resume currentStatus={} executionMode={}", workflowResumeRequest.getWorkflowId(),
                    currentState.getStatus(), executionMode);

            if (executionMode == WorkflowExecutionMode.ASYNC) {
                workflow.resumeWorkflow(workflowResumeRequest);
                log.debug("WfId={} resume signal sent (ASYNC)", workflowResumeRequest.getWorkflowId());
                return buildResponseAndReturn(workflow);
            } else {
                RedisConfiguration redisConfiguration = driftConfiguration.getRedisConfiguration();
                if (redisConfiguration != null && !redisConfiguration.isRedisEnabled()) {
                    throw new ApiException(Response.Status.BAD_REQUEST,
                            "SYNC execution mode requires Redis to be enabled. " +
                            "Set executionMode=ASYNC or enable Redis (redisEnabled=true).");
                }
                redisPubSubService.subscribeAndExecute(workflowResumeRequest.getWorkflowId(), () -> {
                    workflow.resumeWorkflow(workflowResumeRequest);
                    return null;
                }, RESUME);
                log.debug("WfId={} resume signal sent and event received (SYNC)", workflowResumeRequest.getWorkflowId());
                return buildResponseAndReturn(workflow);
            }
        } catch (ApiException e) {
            throw e;
        } catch (WorkflowNotFoundException e) {
            throw new ApiException(Response.Status.NOT_FOUND, e.getCause() != null ? e.getCause().getMessage() : e.getMessage());
        } catch (WorkflowException e) {
            log.error(WORKFLOW_EXCEPTION, e.getMessage(), e);
            throw new ApiException(Response.Status.EXPECTATION_FAILED, e.getCause() != null ? e.getCause().getMessage() : e.getMessage());
        } catch (Exception e) {
            log.error("Unexpected error during workflow resume: {}", e.getMessage(), e);
            throw new ApiException(Response.Status.INTERNAL_SERVER_ERROR, "Failed to resume workflow: " + e.getMessage());
        }
    }

    public void unsidelineWorkflow(String workflowId, String nodeId) {
        log.debug("WfId={} unsidelineWorkflow nodeId={}", workflowId, nodeId);
        try {
            GenericWorkflow workflow = client.newWorkflowStub(GenericWorkflow.class, workflowId);
            workflow.unsidelineWorkflow(nodeId);
            log.debug("WfId={} unsideline signal sent nodeId={}", workflowId, nodeId);
        } catch (WorkflowNotFoundException e) {
            throw new ApiException(Response.Status.NOT_FOUND, e.getCause() != null ? e.getCause().getMessage() : e.getMessage());
        } catch (WorkflowException e) {
            log.error(WORKFLOW_EXCEPTION, e.getMessage(), e);
            throw new ApiException(Response.Status.EXPECTATION_FAILED, e.getCause() != null ? e.getCause().getMessage() : e.getMessage());
        } catch (Exception e) {
            log.error("Unexpected error during node unsideline: {}", e.getMessage(), e);
            throw new ApiException(Response.Status.INTERNAL_SERVER_ERROR, "Failed to unsideline node: " + e.getMessage());
        }
    }

    public void terminateWorkflow(WorkflowTerminateRequest workflowTerminateRequest) {
        log.debug("WfId={} terminateWorkflow", workflowTerminateRequest.getWorkflowId());
        try {
            GenericWorkflow workflow = client.newWorkflowStub(GenericWorkflow.class, workflowTerminateRequest.getWorkflowId());
            workflow.terminateWorkflow(workflowTerminateRequest);
            WorkflowStub untyped = WorkflowStub.fromTyped(workflow);
            untyped.cancel();
            log.debug("WfId={} terminate signal sent and cancel requested", workflowTerminateRequest.getWorkflowId());
        } catch (WorkflowNotFoundException e) {
            throw new ApiException(Response.Status.NOT_FOUND, e.getCause() != null ? e.getCause().getMessage() : e.getMessage());
        } catch (WorkflowException e) {
            log.error(WORKFLOW_EXCEPTION, e.getMessage(), e);
            throw new ApiException(Response.Status.EXPECTATION_FAILED, e.getCause() != null ? e.getCause().getMessage() : e.getMessage());
        } catch (Exception e) {
            log.error("Unexpected error during workflow termination: {}", e.getMessage(), e);
            throw new ApiException(Response.Status.INTERNAL_SERVER_ERROR, "Failed to terminate workflow: " + e.getMessage());
        }
    }

    public WorkflowState getWorkflowState(String workflowId) {
        try {
            GenericWorkflow workflow = client.newWorkflowStub(GenericWorkflow.class, workflowId);
            WorkflowState state = workflow.getWorkflowState();
            log.debug("WfId={} getWorkflowState status={} disposition={} currentNodeRef={}", workflowId, state.getStatus(),
                    state.getDisposition(), state.getCurrentNodeRef());
            return state;
        } catch (WorkflowException e) {
            log.error(WORKFLOW_EXCEPTION, e.getMessage(), e);
            throw new ApiException(Response.Status.EXPECTATION_FAILED, e.getCause().getMessage());
        }
    }

    public WorkflowUtilityResponse executeDisconnectedNode(WorkflowUtilityRequest workflowUtilityRequest) {
        log.debug("WfId={} executeDisconnectedNode node={}", workflowUtilityRequest.getWorkflowId(),
                workflowUtilityRequest.getNode());
        try {
            GenericWorkflow workflow = client.newWorkflowStub(GenericWorkflow.class, workflowUtilityRequest.getWorkflowId());
            workflowUtilityRequest.setThreadContext(RequestThreadContext.get().getLegacyThreadContext());
            WorkflowUtilityResponse response = workflow.executeDisconnectedNode(workflowUtilityRequest);
            log.debug("WfId={} executeDisconnectedNode status={}", workflowUtilityRequest.getWorkflowId(),
                    response == null ? null : response.getStatus());
            return response;
        } catch (WorkflowException e) {
            log.error(WORKFLOW_EXCEPTION, e.getMessage(), e);
            throw new ApiException(Response.Status.EXPECTATION_FAILED, e.getCause().getMessage());
        }
    }

    private WorkflowResponse buildResponseAndReturn(GenericWorkflow workflow) {
        long queryStart = System.currentTimeMillis();
        WorkflowState workflowState = workflow.getWorkflowState();
        View view = workflowState.getView();
        log.debug("WfId={} building response status={} disposition={} currentNodeRef={} queryMs={}", workflowState.getWorkflowId(),
                workflowState.getStatus(), workflowState.getDisposition(), workflowState.getCurrentNodeRef(),
                System.currentTimeMillis() - queryStart);
        return WorkflowResponse.builder()
                .disposition(workflowState.getDisposition())
                .errorMessage(workflowState.getErrorMessage())
                .incidentId(workflowState.getIncidentId())
                .workflowId(workflowState.getWorkflowId())
                .workflowStatus(workflowState.getStatus())
                .view(view)
                .build();
    }

    /**
     * Answered by the history service alone. The getWorkflowState query instead needs a worker, which
     * replays the full event history for any workflow not in its cache (always the case once closed).
     * Status is Temporal's execution status, so WAITING/SIDELINED read as RUNNING.
     */
    private WorkflowResponse describeExistingWorkflow(String workflowId) {
        WorkflowExecution execution = WorkflowExecution.newBuilder().setWorkflowId(workflowId).build();
        DescribeWorkflowExecutionRequest request = DescribeWorkflowExecutionRequest.newBuilder()
                .setNamespace(client.getOptions().getNamespace())
                .setExecution(execution)
                .build();
        // Retried with the SDK's own policy (GrpcRetryer, as the replaced query was), capped so a duplicate
        // start cannot hold a request thread for the SDK's full one-minute retry expiration.
        WorkflowServiceStubs stubs = client.getWorkflowServiceStubs();
        RpcRetryOptions retryOptions = RpcRetryOptions.newBuilder(stubs.getOptions().getRpcRetryOptions())
                .setMaximumAttempts(driftConfiguration.getIdempotentDescribeMaxAttempts())
                .validateBuildWithDefaults();
        try {
            WorkflowExecutionStatus status = new GrpcRetryer(stubs.getServerCapabilities()).retryWithResult(
                    () -> stubs.blockingStub()
                            .describeWorkflowExecution(request)
                            .getWorkflowExecutionInfo()
                            .getStatus(),
                    new GrpcRetryer.GrpcRetryerOptions(retryOptions, null));
            return WorkflowResponse.builder()
                    .workflowId(workflowId)
                    .workflowStatus(toWorkflowStatus(status))
                    .build();
        } catch (StatusRuntimeException e) {
            if (e.getStatus().getCode() == Status.Code.NOT_FOUND) {
                throw new WorkflowNotFoundException(execution, null, e);
            }
            throw e;
        }
    }

    private static WorkflowStatus toWorkflowStatus(WorkflowExecutionStatus status) {
        switch (status) {
            case WORKFLOW_EXECUTION_STATUS_COMPLETED:
                return WorkflowStatus.COMPLETED;
            case WORKFLOW_EXECUTION_STATUS_FAILED:
            case WORKFLOW_EXECUTION_STATUS_TIMED_OUT:
                return WorkflowStatus.FAILED;
            case WORKFLOW_EXECUTION_STATUS_TERMINATED:
            case WORKFLOW_EXECUTION_STATUS_CANCELED:
                return WorkflowStatus.TERMINATED;
            default:
                return WorkflowStatus.RUNNING;
        }
    }

    private WorkflowExecutionMode resolveStartExecutionMode(WorkflowStartRequest request) {
        Optional<WorkflowExecutionMode> parallelMode = loadParallelModeForRequest(request);
        if (parallelMode.isPresent()) {
            return parallelMode.get();
        }
        return request.getWorkflowExecutionMode() != null
                ? request.getWorkflowExecutionMode()
                : WorkflowExecutionMode.SYNC;
    }

    private WorkflowExecutionMode resolveResumeExecutionMode(WorkflowResumeRequest request,
                                                               WorkflowState state) {
        if (state.getExecutionType() == ExecutionType.PARALLEL) {
            return state.getWorkflowExecutionMode() != null
                    ? state.getWorkflowExecutionMode()
                    : WorkflowExecutionMode.ASYNC;
        }
        if (request.getWorkflowExecutionMode() != null) {
            return request.getWorkflowExecutionMode();
        }
        return state.getWorkflowExecutionMode() != null
                ? state.getWorkflowExecutionMode()
                : WorkflowExecutionMode.SYNC;
    }

    private Optional<WorkflowExecutionMode> loadParallelModeForRequest(WorkflowStartRequest request) {
        if (request.getParams() == null) {
            return Optional.empty();
        }
        Object wfId = request.getParams().get(WORKFLOW_ID_PARAM);
        Object version = request.getParams().get(VERSION_PARAM);
        if (wfId == null || version == null) {
            return Optional.empty();
        }
        return executionModeCache.getParallelMode(wfId.toString(), version.toString());
    }
}
