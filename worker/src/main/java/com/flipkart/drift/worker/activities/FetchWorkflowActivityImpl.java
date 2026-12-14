package com.flipkart.drift.worker.activities;

import com.flipkart.drift.persistence.cache.NodeDefinitionCache;
import com.flipkart.drift.persistence.cache.WorkflowCache;
import com.flipkart.drift.worker.model.IssueWorkflowMapping;
import com.flipkart.drift.sdk.model.request.WorkflowStartRequest;
import com.flipkart.drift.commons.model.node.NodeDefinition;
import com.flipkart.drift.commons.model.node.Workflow;
import com.flipkart.drift.commons.model.node.WorkflowNode;
import com.flipkart.drift.worker.service.IssueWorkflowMappingService;
import com.google.inject.Inject;
import io.temporal.activity.Activity;
import lombok.extern.slf4j.Slf4j;

import java.util.Map;

import static com.flipkart.drift.worker.util.Constants.VERSION;
import static com.flipkart.drift.worker.util.Constants.WORKFLOW_ID;

@Slf4j
public class FetchWorkflowActivityImpl implements FetchWorkflowActivity {
    private final WorkflowCache workflowCache;
    private final NodeDefinitionCache nodeDefinitionCache;
    private final IssueWorkflowMappingService issueWorkflowMappingService;

    @Inject
    public FetchWorkflowActivityImpl(WorkflowCache workflowCache,
                                     NodeDefinitionCache nodeDefinitionCache,
                                     IssueWorkflowMappingService issueWorkflowMappingService) {
        this.workflowCache = workflowCache;
        this.nodeDefinitionCache = nodeDefinitionCache;
        this.issueWorkflowMappingService = issueWorkflowMappingService;
    }

    @Override
    public Workflow fetchWorkflow(String workflowId,
                                  String version, String tenant) {
        log.debug("Fetching workflow definition workflowId={} version={} tenant={}", workflowId, version, tenant);
        Workflow workflow =  workflowCache.get(workflowId, version,
                tenant).get();

        // enrich workflow with NodeDefinition data in states
        workflow.getStates().forEach((k, v) -> {
            NodeDefinition nodeDefinition = nodeDefinitionCache.get(v.getResourceId(), v.getResourceVersion(),
                    tenant).get();
            v.setNodeDefinition(nodeDefinition);
            log.debug("Resolved node definition state={} resourceId={} requestedVersion={} resolvedVersion={}", k,
                    v.getResourceId(), v.getResourceVersion(), nodeDefinition.getVersion());
        });
        return workflow;
    }


   @Override
   public Workflow fetchWorkflowBasedOnIssueId(String issueId, String tenant) {
       IssueWorkflowMapping issueWorkflowMapping = issueWorkflowMappingService.getIssueWorkflowMappingForIssue(issueId);
        if (issueWorkflowMapping == null || !issueWorkflowMapping.hasValidConfig()) {
            log.error("No workflow mapping found for issue id: {}", issueId);
            throw Activity.wrap(new RuntimeException("No workflow mapping found for issue id: " + issueId));
        }
        return fetchWorkflow(issueWorkflowMapping.getWorkflowId(), issueWorkflowMapping.getDefaultVersion(), tenant);
    }


    @Override
    public Workflow fetchWorkflowBasedOnRequest(WorkflowStartRequest request) {
        String tenant = request.getThreadContext().getOrDefault("tenant", "fk");

        // Preferred path: explicit workflowId + version in params. No issueDetail required.
        if (request.getParams() != null) {
            Map<String, Object> params = request.getParams();
            Object workflowId = params.get(WORKFLOW_ID);
            Object version = params.get(VERSION);
            if (workflowId != null && version != null) {
                log.debug("Resolving workflow from params workflowId={} version={} tenant={}", workflowId, version, tenant);
                return fetchWorkflow(workflowId.toString(), version.toString(), tenant);
            }
        }

        // Backward-compatible fallback: resolve workflow via issueId mapping.
        String issueId = resolveIssueId(request);
        if (issueId == null || issueId.trim().isEmpty()) {
            throw Activity.wrap(new RuntimeException(
                "Unable to resolve workflow: provide either params." + WORKFLOW_ID +
                " and params." + VERSION + ", or a valid issueDetail.issueId."
            ));
        }

        IssueWorkflowMapping issueWorkflowMapping = issueWorkflowMappingService.getIssueWorkflowMappingForIssue(issueId);
        if (issueWorkflowMapping == null || !issueWorkflowMapping.hasValidConfig()) {
            throw Activity.wrap(new RuntimeException(
                "No workflow mapping found for issue id: " + issueId + 
                ". Please configure workflow mapping."
            ));
        }
        
        boolean isAEnabled = issueWorkflowMapping.isAbEnabled();
        log.debug("Resolved issue mapping issueId={} mapping={} abEnabled={}", issueId, issueWorkflowMapping, isAEnabled);
        if (!isAEnabled) {
            return fetchWorkflow(issueWorkflowMapping.getWorkflowId(), issueWorkflowMapping.getDefaultVersion(), tenant);
        }
        Map<String, String> abRequestMapping = issueWorkflowMappingService.getWorkflowMapping(request, issueWorkflowMapping);
        if (abRequestMapping == null) {
            throw Activity.wrap(new RuntimeException("No workflow mapping found for issue id when AB is enabled: " + issueId));
        }
        log.debug("AB workflow mapping issueId={} mapping={}", issueId, abRequestMapping);
        return fetchWorkflow(abRequestMapping.get(WORKFLOW_ID), abRequestMapping.get(VERSION), tenant);
    }

    @Override
    public WorkflowNode fetchWorkflowNode(String issueId, String nodeName, String tenant) {
        Workflow workflow = fetchWorkflowBasedOnIssueId(issueId, tenant);
        return workflow.getStates().get(nodeName);
    }

    private static String resolveIssueId(WorkflowStartRequest request) {
        return request.getIssueDetail() != null ? request.getIssueDetail().getIssueId() : null;
    }
}
