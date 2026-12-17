package com.flipkart.drift.api.resources;

import com.codahale.metrics.annotation.ExceptionMetered;
import com.codahale.metrics.annotation.Timed;
import com.flipkart.drift.api.exception.ApiException;
import com.flipkart.drift.persistence.dao.ConnectionType;
import com.flipkart.drift.persistence.dao.WorkflowContextHBDao;
import com.flipkart.drift.persistence.entity.WorkflowContextHB;
import com.google.inject.Inject;
import lombok.extern.slf4j.Slf4j;

import javax.validation.constraints.NotEmpty;
import javax.ws.rs.GET;
import javax.ws.rs.Path;
import javax.ws.rs.PathParam;
import javax.ws.rs.Produces;
import javax.ws.rs.core.MediaType;
import javax.ws.rs.core.Response;
import java.io.IOException;

/**
 * Read-only view of a workflow's persisted context (node outputs and resolved node parameters),
 * for the Temporal UI DAG view. Mirrors the worker's /v3/workflow/context/{id} but lives on the
 * API, which is the exposed service. The tenant/client headers are required by RequestFilter but are
 * not matched against the workflow's owner: any caller that knows a workflow id can read its context.
 */
@Slf4j
@Path("/v3")
@Produces(MediaType.APPLICATION_JSON)
public class WorkflowContextResource {
    private final WorkflowContextHBDao workflowContextHBDao;

    @Inject
    public WorkflowContextResource(WorkflowContextHBDao workflowContextHBDao) {
        this.workflowContextHBDao = workflowContextHBDao;
    }

    // Gap: no resource-level tests exist in this module.
    @GET
    @Timed
    @ExceptionMetered
    @Path("/workflow/{workflowId}/context")
    public WorkflowContextHB getWorkflowContext(@NotEmpty @PathParam("workflowId") String workflowId) {
        WorkflowContextHB stored;
        try {
            stored = workflowContextHBDao.get(workflowId, ConnectionType.HOT);
        } catch (IOException e) {
            log.error("Error while fetching workflow context for workflowId: {}", workflowId, e);
            throw new ApiException(Response.Status.INTERNAL_SERVER_ERROR, "Failed to fetch workflow context");
        }
        if (stored == null || stored.getContext() == null) {
            throw new ApiException(Response.Status.NOT_FOUND, "No context found for workflow " + workflowId);
        }
        return stored;
    }
}
