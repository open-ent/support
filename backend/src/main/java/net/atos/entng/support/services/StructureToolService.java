package net.atos.entng.support.services;

import io.vertx.core.Future;
import io.vertx.core.json.JsonObject;
import org.entcore.common.user.UserInfos;

/** Outil d'assistance choisi par chaque établissement (table support.structure_tool). */
public interface StructureToolService {

    /** Clé de l'outil choisi, « NONE » pour aucun, ou null si l'établissement suit la plateforme. */
    Future<String> getTool(String structureId);

    /** Clé de l'outil qui a déjà reçu le ticket ; à défaut, le choix de son établissement ; null pour suivre la plateforme. */
    Future<String> getTicketTool(String ticketId);

    /** Enregistre le choix ; null supprime la ligne : l'établissement suit de nouveau la plateforme. */
    Future<Void> setTool(String structureId, String tool, UserInfos author);

    /** Tickets transmis et pas encore résolus, par outil. Exemple : {"GITHUB": 7}. */
    Future<JsonObject> countOpenTickets(String structureId);
}
