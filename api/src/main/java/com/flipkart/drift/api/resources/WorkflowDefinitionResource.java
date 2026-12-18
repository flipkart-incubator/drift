package com.flipkart.drift.api.resources;

import com.codahale.metrics.annotation.Timed;
import com.flipkart.drift.commons.model.node.Workflow;
import com.flipkart.drift.api.service.builder.WorkflowDefinitionService;
import com.google.inject.Inject;
import com.wordnik.swagger.annotations.Api;
import lombok.extern.slf4j.Slf4j;

import javax.validation.Valid;
import javax.validation.constraints.NotEmpty;
import javax.validation.constraints.NotNull;
import javax.ws.rs.*;
import javax.ws.rs.core.MediaType;
import javax.ws.rs.core.Response;
import java.io.File;

@Path("/workflowDefinition")
@Produces(MediaType.APPLICATION_JSON)
@Api("/workflowDefinition")
@Slf4j
public class WorkflowDefinitionResource {
    private final WorkflowDefinitionService workflowDefinitionService;

    @Inject
    public WorkflowDefinitionResource(WorkflowDefinitionService workflowDefinitionService) {
        this.workflowDefinitionService = workflowDefinitionService;
    }

    @POST
    @Path("/")
    @Timed
    public Response addWorkflow(@Valid @NotNull Workflow workflowData) {
        log.debug("addWorkflow id={} version={}", workflowData.getId(), workflowData.getVersion());
        try {
            Workflow workflowResponse = workflowDefinitionService.addWorkflow(workflowData);
            return Response.ok(workflowResponse).build();
        } catch (Exception e) {
            log.error("addWorkflow failed id={} version={}", workflowData.getId(), workflowData.getVersion(), e);
            return Response.status(Response.Status.INTERNAL_SERVER_ERROR).entity(e.getMessage()).build();
        }
    }

    @PUT
    @Path("/")
    @Timed
    public Response updateWorkflow(@Valid @NotNull Workflow workflowData) {
        log.debug("updateWorkflow id={} version={}", workflowData.getId(), workflowData.getVersion());
        try {
            Workflow workflowResponse = workflowDefinitionService.updateWorkflow(workflowData);
            return Response.ok(workflowResponse).build();
        } catch (Exception e) {
            log.error("updateWorkflow failed id={} version={}", workflowData.getId(), workflowData.getVersion(), e);
            return Response.status(Response.Status.INTERNAL_SERVER_ERROR).entity(e.getMessage()).build();
        }
    }

    @GET
    @Path("/{id}")
    @Timed
    public Response getWorkflowById(@NotEmpty @NotNull @PathParam("id") String id,@NotEmpty @NotNull @QueryParam("version") String version,
                                    @QueryParam("enrichNodeDefinition") @DefaultValue("false") boolean enrichNodeDefinition) {
        log.debug("getWorkflowById id={} version={} enrichNodeDefinition={}", id, version, enrichNodeDefinition);
        try {
            Workflow workflow = workflowDefinitionService.getWorkflowById(id, version, enrichNodeDefinition);
            return Response.ok(workflow).build();
        } catch (Exception e) {
            log.error("getWorkflowById failed id={} version={}", id, version, e);
            return Response.status(Response.Status.INTERNAL_SERVER_ERROR).entity(e.getMessage()).build();
        }
    }

    @POST
    @Path("/{id}/publishWorkflow/")
    @Timed
    public Response publishWorkflow(@NotEmpty @PathParam("id") String id) {
        log.debug("publishWorkflow id={}", id);
        try {
            workflowDefinitionService.publishWorkflow(id);
            return Response.ok().build();
        } catch (Exception e) {
            log.error("publishWorkflow failed id={}", id, e);
            return Response.status(Response.Status.INTERNAL_SERVER_ERROR).entity(e.getMessage()).build();
        }
    }

    @POST
    @Path("/{id}/activate")
    @Timed
    public Response markActive(@NotEmpty @NotNull @PathParam("id") String id, @NotNull @QueryParam("version") Integer versionId) {
        log.debug("markActive id={} version={}", id, versionId);
        try {
            workflowDefinitionService.markActive(id, versionId);
            return Response.ok().build();
        } catch (Exception e) {
            log.error("markActive failed id={} version={}", id, versionId, e);
            return Response.status(Response.Status.INTERNAL_SERVER_ERROR).entity(e.getMessage()).build();
        }
    }

    @GET
    @Path("/treeView/{id}")
    @Produces("image/png")
    public Response getWorkflowDiagram(@NotEmpty @NotNull @PathParam("id") String id, @NotEmpty @NotNull @QueryParam("version") String version, @DefaultValue("light") @QueryParam("mode") String mode) {
        try {
            File workflowDiagram = workflowDefinitionService.getWorkflowDiagram(id, version, mode);
            return Response.ok(workflowDiagram, "image/png")
                    .header("Content-Disposition", "inline; filename=\"" + workflowDiagram.getName() + "\"")
                    .build();
        } catch (Exception e) {
            log.error("getWorkflowDiagram failed id={} version={}", id, version, e);
            return Response.status(Response.Status.INTERNAL_SERVER_ERROR).entity(e.getMessage()).build();
        }
    }
}




