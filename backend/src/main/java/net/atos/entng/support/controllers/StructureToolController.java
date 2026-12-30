package net.atos.entng.support.controllers;

import fr.wseduc.rs.ApiDoc;
import fr.wseduc.rs.Get;
import fr.wseduc.rs.Put;
import fr.wseduc.security.ActionType;
import fr.wseduc.security.SecuredAction;
import fr.wseduc.webutils.request.RequestUtils;
import io.vertx.core.Future;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import net.atos.entng.support.services.ServiceFactory;
import net.atos.entng.support.services.StructureToolService;
import net.atos.entng.support.services.SupportTools;
import org.entcore.common.controller.ControllerHelper;
import org.entcore.common.http.filter.ResourceFilter;
import org.entcore.common.http.filter.SuperAdminFilter;
import org.entcore.common.user.UserUtils;

/** Outil d'assistance choisi pour un établissement, réservé au super-administrateur. Aucun secret n'est renvoyé. */
public class StructureToolController extends ControllerHelper {

    private final SupportTools supportTools;
    private final StructureToolService structureToolService;

    public StructureToolController(ServiceFactory serviceFactory) {
        this.supportTools = serviceFactory.supportTools();
        this.structureToolService = serviceFactory.structureToolService();
    }

    @Get("/structures/:structureId/tool")
    @ApiDoc("Outil d'assistance d'un établissement, outils disponibles et tickets encore ouverts dans chaque outil")
    @SecuredAction(value = "", type = ActionType.RESOURCE)
    @ResourceFilter(SuperAdminFilter.class)
    public void getStructureTool(final HttpServerRequest request) {
        renderTool(request, request.params().get("structureId"));
    }

    @Put("/structures/:structureId/tool")
    @ApiDoc("Choisit l'outil d'assistance d'un établissement : une clé d'outil, NONE (aucun) ou DEFAULT (celui de la plateforme)")
    @SecuredAction(value = "", type = ActionType.RESOURCE)
    @ResourceFilter(SuperAdminFilter.class)
    public void setStructureTool(final HttpServerRequest request) {
        final String structureId = request.params().get("structureId");
        RequestUtils.bodyToJson(request, pathPrefix + "structureTool", body -> {
            final String tool = body.getString("tool");
            if (!SupportTools.DEFAULT.equals(tool) && !SupportTools.NONE.equals(tool)
                    && supportTools.all().stream().noneMatch(t -> t.key.equals(tool))) {
                badRequest(request, SupportTools.ERROR_UNAVAILABLE);
                return;
            }
            UserUtils.getUserInfos(eb, request, user -> {
                if (user == null) {
                    unauthorized(request);
                    return;
                }
                structureToolService.setTool(structureId, SupportTools.DEFAULT.equals(tool) ? null : tool, user)
                        .onSuccess(v -> {
                            log.info(String.format("[Support] Outil d'assistance de l'établissement %s : %s, choisi par %s",
                                    structureId, tool, user.getUserId()));
                            renderTool(request, structureId);
                        })
                        .onFailure(err -> error(request, err));
            });
        });
    }

    private void renderTool(HttpServerRequest request, String structureId) {
        final Future<String> choice = structureToolService.getTool(structureId);
        final Future<JsonObject> openTickets = structureToolService.countOpenTickets(structureId);
        Future.all(choice, openTickets)
                .onSuccess(v -> {
                    final JsonArray tools = new JsonArray();
                    supportTools.all().forEach(t -> tools.add(new JsonObject().put("key", t.key).put("label", t.label)));
                    renderJson(request, new JsonObject()
                            .put("tool", choice.result() == null ? SupportTools.DEFAULT : choice.result())
                            .put("defaultTool", supportTools.getDefaultKey())
                            .put("tools", tools)
                            .put("openTickets", openTickets.result()));
                })
                .onFailure(err -> error(request, err));
    }

    private void error(HttpServerRequest request, Throwable err) {
        log.error("[Support@StructureToolController] " + err.getMessage(), err);
        renderError(request);
    }
}
