package net.atos.entng.support.services.impl;

import fr.wseduc.webutils.Either;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import net.atos.entng.support.enums.TicketStatus;
import net.atos.entng.support.services.StructureToolService;
import org.entcore.common.sql.Sql;
import org.entcore.common.sql.SqlResult;
import org.entcore.common.user.UserInfos;

public class StructureToolServiceSqlImpl implements StructureToolService {

    private final Sql sql;

    public StructureToolServiceSqlImpl(Sql sql) {
        this.sql = sql;
    }

    @Override
    public Future<String> getTool(String structureId) {
        return select("SELECT tool FROM support.structure_tool WHERE structure_id = ?", new JsonArray().add(structureId))
                .map(StructureToolServiceSqlImpl::firstTool);
    }

    @Override
    public Future<String> getTicketTool(String ticketId) {
        final String query = "SELECT coalesce(i.bugtracker, s.tool) AS tool FROM support.tickets AS t" +
                " LEFT JOIN support.bug_tracker_issues AS i ON i.ticket_id = t.id" +
                " LEFT JOIN support.structure_tool AS s ON s.structure_id = t.school_id" +
                " WHERE t.id = ? ORDER BY i.created DESC NULLS LAST LIMIT 1";
        return select(query, new JsonArray().add(Sql.parseId(ticketId))).map(StructureToolServiceSqlImpl::firstTool);
    }

    @Override
    public Future<Void> setTool(String structureId, String tool, UserInfos author) {
        if (tool == null) {
            return select("DELETE FROM support.structure_tool WHERE structure_id = ?", new JsonArray().add(structureId)).mapEmpty();
        }
        final String query = "INSERT INTO support.structure_tool(structure_id, tool, author_id, author_name)" +
                " VALUES (?, ?, ?, ?) ON CONFLICT (structure_id) DO UPDATE SET tool = excluded.tool," +
                " author_id = excluded.author_id, author_name = excluded.author_name, modified = timezone('UTC', NOW())";
        return select(query, new JsonArray().add(structureId).add(tool).add(author.getUserId()).add(author.getUsername())).mapEmpty();
    }

    @Override
    public Future<JsonObject> countOpenTickets(String structureId) {
        final String query = "SELECT i.bugtracker AS tool, count(DISTINCT t.id) AS nb FROM support.tickets AS t" +
                " INNER JOIN support.bug_tracker_issues AS i ON i.ticket_id = t.id" +
                " WHERE t.school_id = ? AND t.status NOT IN (?, ?) GROUP BY i.bugtracker";
        return select(query, new JsonArray().add(structureId).add(TicketStatus.RESOLVED.status()).add(TicketStatus.CLOSED.status()))
                .map(rows -> {
                    final JsonObject counts = new JsonObject();
                    for (int i = 0; i < rows.size(); i++) {
                        counts.put(rows.getJsonObject(i).getString("tool"), rows.getJsonObject(i).getLong("nb"));
                    }
                    return counts;
                });
    }

    private static String firstTool(JsonArray rows) {
        return rows.isEmpty() ? null : rows.getJsonObject(0).getString("tool");
    }

    private Future<JsonArray> select(String query, JsonArray values) {
        final Promise<JsonArray> promise = Promise.promise();
        sql.prepared(query, values, SqlResult.validResultHandler((Either<String, JsonArray> res) -> {
            if (res.isLeft()) {
                promise.fail(res.left().getValue());
            } else {
                promise.complete(res.right().getValue());
            }
        }));
        return promise.future();
    }
}
