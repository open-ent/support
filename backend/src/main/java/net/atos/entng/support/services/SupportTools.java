package net.atos.entng.support.services;

import io.vertx.core.Future;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.core.logging.Logger;
import io.vertx.core.logging.LoggerFactory;
import net.atos.entng.support.enums.BugTracker;
import net.atos.entng.support.enums.BugTrackerSyncType;

import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Outils d'assistance configurés sur la plateforme, et choix du bon outil pour un ticket.
 * <p>
 * Chaque outil a une clé, enregistrée avec l'établissement qui l'a choisi et avec chaque ticket transmis. Exemple : « GITHUB »,
 * « GLPI », ou « GLPI-BRETAGNE » pour un second GLPI. L'outil par défaut vient de {@code bug-tracker-name}, les autres de la liste
 * {@code support-tools} :
 * <pre>
 * bug-tracker-name: GITHUB
 * support-tools:
 *   - key: GLPI            # clé ; à défaut, le type
 *     type: GLPI
 *     label: "GLPI"
 *     glpi-url: "https://glpi.exemple.fr"
 * </pre>
 */
public class SupportTools {

    /** Choix « aucun outil » : les tickets restent dans l'ENT. */
    public static final String NONE = "NONE";
    /** Choix « outil de la plateforme » : aucune ligne n'est enregistrée pour l'établissement. */
    public static final String DEFAULT = "DEFAULT";
    /** Erreur : l'établissement a choisi un outil retiré de la plateforme. */
    public static final String ERROR_UNAVAILABLE = "support.escalation.error.tool.unavailable";
    /** Erreur : l'établissement a choisi de ne transmettre à aucun outil. */
    public static final String ERROR_NONE = "support.escalation.error.no.tool";

    private static final Logger log = LoggerFactory.getLogger(SupportTools.class);
    private static final String TOOLS = "support-tools";
    /** Réglages qu'un second outil du même type doit porter lui-même. */
    private static final Map<BugTracker, List<String>> OWN_CONNECTION = Map.of(
            BugTracker.GLPI, List.of("glpi-url", "glpi-app-token", "glpi-user-token"));

    /** Réglages d'un outil : ceux de la plateforme, complétés ou remplacés par les siens. */
    public static class Definition {
        public final String key;
        public final BugTracker type;
        public final String label;
        public final JsonObject config;

        Definition(String key, BugTracker type, String label, JsonObject config) {
            this.key = key;
            this.type = type;
            this.label = label;
            this.config = config;
        }
    }

    /** Outil prêt à l'emploi : son service d'escalade et ses requêtes, qui ne voient que ses propres tickets. */
    public static class Tool {
        public final String key;
        public final String label;
        public final EscalationService escalation;
        public final TicketServiceSql sql;

        public Tool(String key, String label, EscalationService escalation, TicketServiceSql sql) {
            this.key = key;
            this.label = label;
            this.escalation = escalation;
            this.sql = sql;
        }

        public boolean isAsync() {
            return escalation.getBugTrackerType().getBugTrackerSyncType() == BugTrackerSyncType.ASYNC;
        }
    }

    private final Map<String, Tool> tools = new LinkedHashMap<>();
    private final String defaultKey;
    private final StructureToolService structureToolService;

    /** @param tools outils actifs, l'outil par défaut en premier ; vide si l'escalade est désactivée */
    public SupportTools(Collection<Tool> tools, StructureToolService structureToolService) {
        tools.forEach(tool -> this.tools.put(tool.key, tool));
        this.defaultKey = tools.isEmpty() ? null : tools.iterator().next().key;
        this.structureToolService = structureToolService;
    }

    /** Lit la configuration : l'outil par défaut en premier. Une ligne invalide de la liste est ignorée et signalée au journal. */
    public static Collection<Definition> definitions(JsonObject config) {
        final Map<String, Definition> found = new LinkedHashMap<>();
        final BugTracker defaultType = BugTracker.valueOf(
                config.getString("bug-tracker-name", BugTracker.REDMINE.toString()).toUpperCase());
        found.put(defaultType.name(), new Definition(defaultType.name(), defaultType, defaultType.name(), config));

        final JsonArray list = config.getJsonArray(TOOLS, new JsonArray());
        for (int i = 0; i < list.size(); i++) {
            final JsonObject entry = list.getJsonObject(i);
            final Definition definition = definition(config, entry);
            if (definition != null) {
                found.put(definition.key, definition);
            }
        }
        return Collections.unmodifiableCollection(found.values());
    }

    private static Definition definition(JsonObject config, JsonObject entry) {
        final BugTracker type;
        try {
            type = BugTracker.valueOf(entry.getString("type", "").toUpperCase());
        } catch (IllegalArgumentException e) {
            log.error("[Support] support-tools : type d'outil inconnu « " + entry.getString("type") + " », ligne ignorée");
            return null;
        }
        final String key = entry.getString("key", type.name()).toUpperCase();
        // 32 caractères : taille de la colonne bugtracker
        if (!key.matches("[A-Z0-9_-]{1,32}") || NONE.equals(key) || DEFAULT.equals(key)) {
            log.error("[Support] support-tools : clé d'outil refusée « " + key + " », ligne ignorée");
            return null;
        }
        // PIVOT ne peut être que l'outil de la plateforme : en second, ses tickets seraient enregistrés sous l'outil par défaut.
        if (type == BugTracker.PIVOT && !type.name().equalsIgnoreCase(config.getString("bug-tracker-name"))) {
            log.error("[Support] support-tools : PIVOT ne peut pas être un outil supplémentaire, ligne « " + key + " » ignorée");
            return null;
        }
        if (!key.equals(type.name())) {
            // Seul GLPI sait cohabiter avec un autre outil du même type : les autres cherchent leurs tickets par type, et les
            // réponses d'un second GitHub iraient aux tickets du premier (le numéro seul les désigne).
            final List<String> connection = OWN_CONNECTION.get(type);
            if (connection == null) {
                log.error("[Support] support-tools : un seul outil " + type.name() + " possible, ligne « " + key + " » ignorée");
                return null;
            }
            // Sans ses propres réglages, « GLPI-BRETAGNE » reprendrait l'adresse du GLPI commun et y enverrait ses tickets.
            for (String setting : connection) {
                if (entry.getString(setting, "").isEmpty()) {
                    log.error("[Support] support-tools : réglage « " + setting + " » absent, ligne « " + key + " » ignorée");
                    return null;
                }
            }
        }
        final JsonObject merged = config.copy().mergeIn(entry);
        merged.remove(TOOLS);
        return new Definition(key, type, entry.getString("label", key), merged);
    }

    public Collection<Tool> all() {
        return Collections.unmodifiableCollection(tools.values());
    }

    public String getDefaultKey() {
        return defaultKey;
    }

    /** Outil d'une clé ; sans clé, l'outil par défaut. Null si l'outil n'est pas (ou plus) configuré. */
    public Tool get(String key) {
        return tools.get(key == null || key.isEmpty() ? defaultKey : key);
    }

    /** Outil qui reçoit les événements envoyés par le bus : l'outil asynchrone (PIVOT) s'il existe, sinon celui par défaut. */
    public Tool forBusEvents() {
        return tools.values().stream().filter(Tool::isAsync).findFirst().orElse(get(null));
    }

    /** Outil choisi par un établissement. Échec : ERROR_NONE (aucun outil voulu) ou ERROR_UNAVAILABLE (outil retiré). */
    public Future<Tool> forStructure(String structureId) {
        return structureToolService.getTool(structureId).compose(this::resolve);
    }

    /**
     * Outil d'un ticket : celui qui l'a déjà reçu, sinon celui de son établissement.
     * Exemple : ticket transmis à GitHub, puis l'établissement passe à GLPI : ce ticket reste suivi dans GitHub.
     */
    public Future<Tool> forTicket(String ticketId) {
        return structureToolService.getTicketTool(ticketId).compose(this::resolve);
    }

    private Future<Tool> resolve(String key) {
        if (NONE.equals(key)) {
            return Future.failedFuture(ERROR_NONE);
        }
        final Tool tool = get(key);
        return tool == null ? Future.failedFuture(ERROR_UNAVAILABLE) : Future.succeededFuture(tool);
    }
}
