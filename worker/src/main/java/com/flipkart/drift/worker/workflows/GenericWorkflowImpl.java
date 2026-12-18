package com.flipkart.drift.worker.workflows;

import com.codahale.metrics.annotation.Timed;
import com.flipkart.drift.commons.model.enums.WaitSemantics;
import com.flipkart.drift.sdk.model.enums.WorkflowExecutionMode;
import com.flipkart.drift.worker.activities.FetchWorkflowActivity;
import com.flipkart.drift.worker.activities.WorkflowContextManagerActivity;
import com.flipkart.drift.worker.model.activity.ActivityThinResponse;
import com.flipkart.drift.sdk.model.request.WorkflowResumeRequest;
import com.flipkart.drift.sdk.model.request.WorkflowStartRequest;
import com.flipkart.drift.sdk.model.request.WorkflowTerminateRequest;
import com.flipkart.drift.sdk.model.request.WorkflowUtilityRequest;
import com.flipkart.drift.sdk.model.response.WorkflowUtilityResponse;
import com.flipkart.drift.sdk.model.enums.WorkflowStatus;
import com.flipkart.drift.commons.model.node.Workflow;
import com.flipkart.drift.commons.model.node.WorkflowNode;
import com.flipkart.drift.commons.model.temporal.WorkflowState;
import com.flipkart.drift.worker.temporal.ActivityOptionsBuilderHolder;
import com.flipkart.drift.worker.temporal.OptionsStore;
import io.temporal.failure.ApplicationFailure;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.Logger;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.flipkart.drift.worker.util.Constants.VERSION;
import static com.flipkart.drift.worker.util.Constants.WORKFLOW_ID;

@Data
@Slf4j
public class GenericWorkflowImpl implements com.flipkart.drift.workflows.GenericWorkflow {
    private static final ClassLoader classLoader = GenericWorkflowImpl.class.getClassLoader();
    private final Logger logger = io.temporal.workflow.Workflow.getLogger(GenericWorkflowImpl.class);
    private final WorkflowNodeExecutor nodeExecutor;
    private WorkflowState workflowState;
    private boolean parallelExecutionActive;
    private ParallelWorkflowEngine parallelEngine;

    public GenericWorkflowImpl() {
        this.workflowState = new WorkflowState();
        this.nodeExecutor = new WorkflowNodeExecutor(workflowState);
    }

    @Override
    @Timed(name = "workflow.start.duration")
    public void startWorkflow(WorkflowStartRequest workflowStartRequest) {
        try {
            logger.debug("WfId={} startWorkflow mode={}", io.temporal.workflow.Workflow.getInfo().getWorkflowId(),
                    workflowStartRequest.getWorkflowExecutionMode());
            logger.debug("WfId={} first workflow task delayMs={}", io.temporal.workflow.Workflow.getInfo().getWorkflowId(),
                    io.temporal.workflow.Workflow.currentTimeMillis()
                            - io.temporal.workflow.Workflow.getInfo().getRunStartedTimestampMillis());
            initializeWorkflow(workflowStartRequest);
            Workflow workflow = fetchDsl(workflowStartRequest);
            if (workflow == null) {
                throw ApplicationFailure.newNonRetryableFailure(
                        "Workflow not found for issueId: " + safeIssueId(workflowStartRequest),
                        "WORKFLOW_NOT_FOUND"
                );
            }
            logger.debug("WfId={} dsl fetched workflowDefinition={} startNode={} nodeCount={} parallel={} postCompletionNodes={}",
                    workflowState.getWorkflowId(), workflow.getId(), workflow.getStartNode(),
                    workflow.getStates() != null ? workflow.getStates().size() : 0, workflow.isParallel(),
                    workflow.getPostWorkflowCompletionNodes());
            WorkflowNode currentNode = workflow.getStates().get(workflow.getStartNode());
            if (currentNode == null) {
                throw ApplicationFailure.newNonRetryableFailure(
                        "Start node not found in workflow: " + workflow.getStartNode(),
                        "START_NODE_NOT_FOUND"
                );
            }
            if (workflow.isParallel()) {
                parallelExecutionActive = true;
                this.workflowState.setExecutionType(com.flipkart.drift.commons.model.enums.ExecutionType.PARALLEL);
                parallelEngine = new ParallelWorkflowEngine(workflowState, nodeExecutor);
                resolveParallelExecutionMode(workflow, workflowStartRequest);
                parallelEngine.execute(workflow, workflowStartRequest, workflowStartRequest.getThreadContext());
            } else {
                executeWorkflowNodes(workflow, currentNode, workflowStartRequest.getWorkflowId(),
                        workflowStartRequest.getThreadContext(), workflowStartRequest);
            }

        } catch (Exception e) {
            logger.error("Error while executing workflow: {}", e.getMessage(), e);
            this.workflowState.setStatus(WorkflowStatus.FAILED);
            if (this.workflowState.getErrorMessage() == null) {
                this.workflowState.setErrorMessage(e.getMessage());
            }
            if (e instanceof ApplicationFailure) {
                throw e;
            }
            throw ApplicationFailure.newNonRetryableFailureWithCause(
                    "Error while executing workflow: " + e.getMessage(),
                    "WORKFLOW_FAILED", e
            );
        }
    }

    @Override
    @Timed(name = "workflow.resume.duration")
    public void resumeWorkflow(WorkflowResumeRequest workflowResumeRequest) {
        try {
            logger.debug("WfId={} resumeWorkflow eventType={} mode={} currentStatus={} parallel={}", workflowState.getWorkflowId(),
                    workflowResumeRequest.getEventType(), workflowResumeRequest.getWorkflowExecutionMode(),
                    workflowState.getStatus(), parallelExecutionActive);
            String nodeRef = parallelExecutionActive && parallelEngine != null
                    ? parallelEngine.resolveNodeForEventType(workflowResumeRequest.getEventType())
                    : this.workflowState.getCurrentNodeRef();

            if (nodeRef != null) {
                io.temporal.workflow.Workflow.newActivityStub(WorkflowContextManagerActivity.class, ActivityOptionsBuilderHolder.get().buildContextOptions())
                        .resumeWorkflowState(workflowResumeRequest, nodeRef);
            }

            String eventType = workflowResumeRequest.getEventType();
            if (eventType != null) {
                if (this.workflowState.getReceivedEventTypes() == null) {
                    this.workflowState.setReceivedEventTypes(new java.util.HashSet<>());
                }
                this.workflowState.getReceivedEventTypes().add(eventType);
            }

            if (!parallelExecutionActive && isResumeConditionMet()) {
                this.workflowState.setStatus(WorkflowStatus.RUNNING);
            }
            logger.debug("WfId={} resumeWorkflow done nodeRef={} eventType={} status={} receivedEventTypes={}",
                    workflowState.getWorkflowId(), nodeRef, eventType, workflowState.getStatus(),
                    workflowState.getReceivedEventTypes());
        } catch (Exception e) {
            logger.error("Error resuming workflow: {}", e.getMessage(), e);
            this.workflowState.setStatus(WorkflowStatus.FAILED);
            this.workflowState.setErrorMessage(e.getMessage());
            throw ApplicationFailure.newNonRetryableFailureWithCause(
                    "Failed to resume workflow: " + e.getMessage(),
                    "RESUME_FAILED", e
            );
        }
    }

    /**
     * Returns true when the workflow should transition from WAITING to RUNNING.
     *
     * Legacy path (no ON_EVENT semantics): waitSemantics is null → first call always unblocks.
     * ANY: first event received unblocks.
     * ALL: every event in expectedEventTypes must be present in receivedEventTypes.
     */
    private boolean isResumeConditionMet() {
        WaitSemantics semantics = this.workflowState.getWaitSemantics();
        if (semantics == null) {
            return true;
        }
        Set<String> received = this.workflowState.getReceivedEventTypes();
        List<String> expected = this.workflowState.getExpectedEventTypes();
        boolean met;
        if (semantics == WaitSemantics.ANY) {
            met = received != null && expected != null && !Collections.disjoint(received, expected);
        } else {
            // ALL
            met = received != null && expected != null && received.containsAll(expected);
        }
        if (met) {
            drainConsumedEvents(expected, received);
        }
        return met;
    }

    // Remove events that were consumed by the current WaitNode so they don't
    // pollute the receivedEventTypes set for subsequent WaitNodes.
    private void drainConsumedEvents(List<String> expected, Set<String> received) {
        if (expected != null && received != null) {
            received.removeAll(expected);
        }
    }

    @Override
    public void unsidelineWorkflow(String nodeId) {
        if (parallelExecutionActive && parallelEngine != null) {
            parallelEngine.unsideline(nodeId);
        } else {
            logger.warn("WfId: {} Unsideline signal received for node {} but workflow is not in parallel mode; ignoring",
                    workflowState.getWorkflowId(), nodeId);
        }
    }

    @Override
    public void terminateWorkflow(WorkflowTerminateRequest workflowTerminateRequest) {
        logger.debug("WfId={} terminateWorkflow previousStatus={}", workflowState.getWorkflowId(), workflowState.getStatus());
        this.workflowState.setStatus(WorkflowStatus.TERMINATED);
    }


    @Override
    public WorkflowState getWorkflowState() {
        return this.workflowState;
    }

    private void executeWorkflowNodes(Workflow workflow, WorkflowNode currentNode, String workflowId, Map<String, String> threadContext, WorkflowStartRequest workflowStartRequest) {
        int iteration = 0;
        while (currentNode != null) {
            ActivityThinResponse activityThinResponse;
            try {
                logger.info("WfId : {} Running node: {}", workflowId, currentNode.getInstanceName());
                logger.debug("WfId={} node={} iteration={} enter parameters={}", workflowId, currentNode.getInstanceName(),
                        ++iteration, currentNode.getParameters());
                activityThinResponse = nodeExecutor.executeNode(currentNode, threadContext, workflowStartRequest);
            } catch (Exception e) {
                String failedNode = currentNode.getInstanceName();
                currentNode = nodeExecutor.handleNodeExecutionError(e, workflow);
                logger.debug("WfId={} node={} failed error={} fallbackNode={}", workflowId, failedNode, e.getMessage(),
                        currentNode.getInstanceName());
                continue;
            }
            if (activityThinResponse != null) {
                nodeExecutor.handleNodeResponseStatus(workflowId, activityThinResponse, workflow, threadContext);
            }
            logger.debug("WfId={} node={} exit status={} nextNode={}", workflowId, currentNode.getInstanceName(),
                    workflowState.getStatus(), currentNode.getNextNode());
            currentNode = workflow.getStates().get(currentNode.getNextNode());
        }
        logger.debug("WfId={} no further node, loop ended status={}", workflowId, workflowState.getStatus());
    }

    private void initializeWorkflow(WorkflowStartRequest workflowStartRequest) {
        this.workflowState.setIncidentId(workflowStartRequest.getIncidentId());
        this.workflowState.setWorkflowId(io.temporal.workflow.Workflow.getInfo().getWorkflowId());
        this.workflowState.setStatus(WorkflowStatus.CREATED);
        this.workflowState.setIssueDetail(workflowStartRequest.getIssueDetail());
        // Capture explicit DSL identity so disconnected nodes can resolve without issueId.
        if (workflowStartRequest.getParams() != null) {
            Object dslWorkflowId = workflowStartRequest.getParams().get(WORKFLOW_ID);
            Object dslVersion = workflowStartRequest.getParams().get(VERSION);
            if (dslWorkflowId != null && dslVersion != null) {
                this.workflowState.setWorkflowDslId(dslWorkflowId.toString());
                this.workflowState.setWorkflowVersion(dslVersion.toString());
            }
        }
        this.workflowState.setWorkflowExecutionMode(
                workflowStartRequest.getWorkflowExecutionMode() != null
                        ? workflowStartRequest.getWorkflowExecutionMode()
                        : WorkflowExecutionMode.SYNC
        );
        long createStart = io.temporal.workflow.Workflow.currentTimeMillis();
        io.temporal.workflow.Workflow.newActivityStub(WorkflowContextManagerActivity.class, ActivityOptionsBuilderHolder.get().buildContextOptions())
                .persistWorkflowState(workflowStartRequest, io.temporal.workflow.Workflow.getInfo().getWorkflowId());
        logger.debug("WfId={} context create durationMs={}", workflowState.getWorkflowId(),
                io.temporal.workflow.Workflow.currentTimeMillis() - createStart);
    }

    private void resolveParallelExecutionMode(Workflow workflow, WorkflowStartRequest workflowStartRequest) {
        WorkflowExecutionMode mode = workflow.getWorkflowExecutionMode() != null
                ? workflow.getWorkflowExecutionMode()
                : WorkflowExecutionMode.ASYNC;
        this.workflowState.setWorkflowExecutionMode(mode);
    }

    private Workflow fetchDsl(WorkflowStartRequest workflowRequest) {
        log.info("Fetching workflow DSL for issueId: {}", safeIssueId(workflowRequest));
        FetchWorkflowActivity fetchWorkflowActivity = io.temporal.workflow.Workflow.newActivityStub(
                FetchWorkflowActivity.class, OptionsStore.activityOptions);
        long fetchStart = io.temporal.workflow.Workflow.currentTimeMillis();
        Workflow workflow = fetchWorkflowActivity.fetchWorkflowBasedOnRequest(workflowRequest);
        logger.debug("WfId={} dsl fetch durationMs={}", workflowState.getWorkflowId(),
                io.temporal.workflow.Workflow.currentTimeMillis() - fetchStart);
        return workflow;
    }

    private static String safeIssueId(WorkflowStartRequest request) {
        return request != null && request.getIssueDetail() != null
                ? request.getIssueDetail().getIssueId() : null;
    }

    @Timed(name = "workflow.execute.disconnected.duration")
    @Override
    public WorkflowUtilityResponse executeDisconnectedNode(WorkflowUtilityRequest workflowUtilityRequest) {
        String tenant = workflowUtilityRequest.getThreadContext().getOrDefault("tenant", "fk");
        FetchWorkflowActivity fetchWorkflowActivity = io.temporal.workflow.Workflow.newActivityStub(
                FetchWorkflowActivity.class, OptionsStore.activityOptions);
        String node = workflowUtilityRequest.getNode();
        logger.debug("WfId={} executeDisconnectedNode node={}", workflowState.getWorkflowId(), node);

        WorkflowNode workflowNode;
        if (this.workflowState.getWorkflowDslId() != null
                && this.workflowState.getWorkflowVersion() != null) {
            // Preferred path: resolve directly via the workflow DSL identity captured at start.
            // Kept consistent with FetchWorkflowActivityImpl#fetchWorkflowBasedOnRequest, which
            // also prefers params.workflowId/version over issueId.
            Workflow workflow = fetchWorkflowActivity.fetchWorkflow(
                    this.workflowState.getWorkflowDslId(),
                    this.workflowState.getWorkflowVersion(), tenant);
            workflowNode = workflow.getStates().get(node);
        } else {
            String issueId = this.workflowState.getIssueDetail() != null
                    ? this.workflowState.getIssueDetail().getIssueId() : null;
            if (issueId == null || issueId.trim().isEmpty()) {
                throw ApplicationFailure.newNonRetryableFailure(
                        "Cannot execute disconnected node: workflow has neither workflowId/version nor issueId.",
                        "WORKFLOW_RESOLUTION_FAILED"
                );
            }
            // Backward-compatible fallback: resolve via issue mapping.
            workflowNode = fetchWorkflowActivity.fetchWorkflowNode(issueId, node, tenant);
        }
        return nodeExecutor.executeWorkflowNode(workflowUtilityRequest, workflowNode);
    }
}