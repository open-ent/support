package net.atos.entng.support.services;

import fr.wseduc.mongodb.MongoDb;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import io.vertx.core.logging.Logger;
import io.vertx.core.logging.LoggerFactory;
import net.atos.entng.support.EscalationServiceFactory;
import net.atos.entng.support.constants.JiraTicket;
import net.atos.entng.support.enums.BugTracker;
import net.atos.entng.support.services.impl.StructureToolServiceSqlImpl;
import net.atos.entng.support.services.impl.TicketServiceImpl;
import net.atos.entng.support.services.impl.TicketServiceSqlImpl;
import net.atos.entng.support.services.impl.UserServiceDirectoryImpl;
import org.entcore.common.neo4j.Neo4j;
import org.entcore.common.sql.Sql;
import org.entcore.common.storage.Storage;

import java.util.ArrayList;
import java.util.List;

import static fr.wseduc.webutils.Server.getEventBus;

public class ServiceFactory {
    private static final Logger log = LoggerFactory.getLogger(ServiceFactory.class);
    private final Vertx vertx;
    private final Storage storage;
    private final Neo4j neo4j;
    private final Sql sql;
    private final MongoDb mongoDb;
    private final JsonObject config;
    private final BugTracker bugTrackerType;
    private SupportTools supportTools;

    public ServiceFactory(Vertx vertx, Storage storage, Neo4j neo4j, Sql sql, MongoDb mongoDb, JsonObject config
            , BugTracker bugTrackerType) {
        this.vertx = vertx;
        this.storage = storage;
        this.neo4j = neo4j;
        this.sql = sql;
        this.mongoDb = mongoDb;
        this.config = config;
        this.bugTrackerType = bugTrackerType;
    }

    public TicketService ticketService() {
        return new TicketServiceImpl(this.ticketServiceSql());
    }

    public TicketServiceSql ticketServiceSql() {
        return new TicketServiceSqlImpl(bugTrackerType);
    }

    public UserService userService() {
        return new UserServiceDirectoryImpl(getEventBus(vertx), neo4j);
    }

    public StructureToolService structureToolService() {
        return new StructureToolServiceSqlImpl(sql);
    }

    /** Outils d'assistance actifs ; construits une seule fois, car chacun peut lancer une relecture périodique. */
    public synchronized SupportTools supportTools() {
        if (supportTools == null) {
            final List<SupportTools.Tool> tools = new ArrayList<>();
            if (config.getBoolean(JiraTicket.ACTIVATE_ESCALATION, false)) {
                for (SupportTools.Definition definition : SupportTools.definitions(config)) {
                    final TicketServiceSql toolSql = new TicketServiceSqlImpl(definition.type, definition.key);
                    try {
                        tools.add(new SupportTools.Tool(definition.key, definition.label,
                                EscalationServiceFactory.makeEscalationService(definition.type, vertx, definition.config,
                                        toolSql, this.userService(), storage), toolSql));
                    } catch (RuntimeException e) {
                        if (tools.isEmpty()) {
                            throw e; // outil par défaut mal réglé : le module ne démarre pas, comme avant
                        }
                        log.error("[Support] Outil « " + definition.key + " » mal réglé, ignoré", e);
                    }
                }
            }
            supportTools = new SupportTools(tools, this.structureToolService());
        }
        return supportTools;
    }

    public Storage getStorage() {
        return storage;
    }
}