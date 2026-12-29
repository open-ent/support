package net.atos.entng.support.services.impl;

import fr.wseduc.webutils.Either;
import io.vertx.core.Future;
import io.vertx.core.Handler;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.eventbus.Message;
import io.vertx.core.http.HttpHeaders;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.RequestOptions;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.core.logging.Logger;
import io.vertx.core.logging.LoggerFactory;
import net.atos.entng.support.Attachment;
import net.atos.entng.support.Comment;
import net.atos.entng.support.Issue;
import net.atos.entng.support.Ticket;
import net.atos.entng.support.enums.BugTracker;
import net.atos.entng.support.enums.TicketStatus;
import net.atos.entng.support.services.EscalationService;
import net.atos.entng.support.services.TicketServiceSql;
import net.atos.entng.support.services.UserService;
import org.entcore.common.neo4j.Neo4j;
import org.entcore.common.remote.RemoteClient;
import org.entcore.common.storage.Storage;
import org.entcore.common.user.UserInfos;
import org.entcore.common.utils.Id;

import java.net.URI;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Escalade des tickets de l'ENT vers GLPI par son interface de programmation historique (« /apirest.php »).
 * <p>
 * Réglages (section du module « support » dans ent-core.yaml) :
 * <ul>
 *   <li>{@code glpi-url}        — adresse publique de GLPI, par exemple {@code https://glpi.ent-scolaire.fr}</li>
 *   <li>{@code glpi-app-token}  — jeton d'application du client d'API de GLPI (secret)</li>
 *   <li>{@code glpi-user-token} — jeton d'API du compte de service (secret ; profil « Self-Service » suffisant)</li>
 * </ul>
 * Les jetons ne sont jamais écrits dans les journaux.
 * <p>
 * Périmètre du premier lot : transmettre un ticket, le relire, le commenter, rafraîchir son état. Pas encore : pièces jointes
 * (non transmises à GLPI), relecture périodique de tous les tickets, réception d'événements envoyés par GLPI.
 * <p>
 * Le profil « Self-Service » peut créer, lire et commenter un ticket mais pas le supprimer (constaté en production le 29/12/2026).
 */
public class EscalationServiceGlpiImpl implements EscalationService {

    private static final Logger log = LoggerFactory.getLogger(EscalationServiceGlpiImpl.class);

    private final RemoteClient glpiClient;
    private final String cheminApi;
    private final String appToken;
    private final String userToken;
    private final TicketServiceSql ticketServiceSql;
    private final UserService userService;
    private final Storage storage;
    /** Jeton de session GLPI, ouvert à la première demande puis renouvelé s'il est refusé. */
    private final AtomicReference<String> sessionToken = new AtomicReference<>();

    public EscalationServiceGlpiImpl(Vertx vertx, JsonObject config, TicketServiceSql ts,
                                     UserService us, Storage storage) {
        this.ticketServiceSql = ts;
        this.userService = us;
        this.storage = storage;
        this.appToken = config.getString("glpi-app-token", "");
        this.userToken = config.getString("glpi-user-token", "");

        final String url = config.getString("glpi-url", "");
        final JsonObject client = clientDepuisUrl(url);
        this.cheminApi = client.getString("chemin") + "/apirest.php";
        // « chemin » n'est pas un réglage du client : il est retiré avant de le construire
        final JsonObject confClient = client.copy();
        confClient.remove("chemin");
        confClient.put("poolSize", 5).put("keepAlive", true);
        this.glpiClient = new RemoteClient(vertx, confClient);
        // Vérifié au démarrage pour que l'oubli d'un réglage se voie tout de suite dans le journal, sans afficher de secret.
        if (url.isEmpty() || appToken.isEmpty() || userToken.isEmpty()) {
            log.warn("[Support] GLPI : réglage incomplet (glpi-url, glpi-app-token et glpi-user-token sont obligatoires)");
        }
    }

    @Override
    public BugTracker getBugTrackerType() {
        return BugTracker.GLPI;
    }

    // ------------------------------------------------------------------ fonctions pures (testées)

    /**
     * Décompose l'adresse de GLPI en réglages du client HTTP.
     * Exemple : {@code https://glpi.ent-scolaire.fr} donne hôte « glpi.ent-scolaire.fr », port 443, ssl vrai, chemin « ».
     * Exemple : {@code http://localhost:9081/glpi/} donne hôte « localhost », port 9081, ssl faux, chemin « /glpi ».
     */
    public static JsonObject clientDepuisUrl(String url) {
        String adresse = (url == null || url.isEmpty()) ? "https://localhost" : url.trim();
        URI uri = URI.create(adresse);
        boolean ssl = !"http".equalsIgnoreCase(uri.getScheme());
        int port = uri.getPort() > 0 ? uri.getPort() : (ssl ? 443 : 80);
        String chemin = uri.getPath() == null ? "" : uri.getPath();
        while (chemin.endsWith("/")) {
            chemin = chemin.substring(0, chemin.length() - 1);
        }
        return new JsonObject()
                .put("host", uri.getHost() == null ? "localhost" : uri.getHost())
                .put("port", port)
                .put("ssl", ssl)
                .put("chemin", chemin);
    }

    /**
     * Correspondance des statuts GLPI (1 à 6) vers ceux de l'ENT.
     * Un ticket transmis est déjà pris en charge du point de vue de l'ENT, donc « Nouveau » vaut « Ouvert » (comme pour Zendesk).
     * <pre>
     * 1 Nouveau, 2 En cours (attribué), 3 En cours (planifié)  → OPENED
     * 4 En attente                                              → WAITING
     * 5 Résolu                                                  → RESOLVED
     * 6 Clos                                                    → CLOSED
     * </pre>
     * Une valeur inconnue donne OPENED : mieux vaut un ticket resté ouvert qu'un ticket fermé à tort.
     */
    public static TicketStatus statutEnt(int statutGlpi) {
        switch (statutGlpi) {
            case 4:
                return TicketStatus.WAITING;
            case 5:
                return TicketStatus.RESOLVED;
            case 6:
                return TicketStatus.CLOSED;
            default:
                return TicketStatus.OPENED;
        }
    }

    /** Échappe les caractères qui seraient lus comme du HTML : GLPI affiche le contenu d'un ticket en HTML. */
    public static String echapperHtml(String texte) {
        if (texte == null) {
            return "";
        }
        return texte.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    /**
     * Contenu du ticket GLPI : en-tête (auteur, établissement, catégorie, numéro du ticket de l'ENT) puis description.
     * Exemple : auteur « Jeanne Martin », établissement « Collège Les Lilas (0291104T) », ticket ENT n° 42.
     */
    public static String contenuTicket(Ticket ticket, String auteur, String etablissement) {
        StringBuilder sb = new StringBuilder();
        sb.append("<p><strong>Auteur :</strong> ").append(echapperHtml(auteur)).append("<br>");
        sb.append("<strong>Établissement :</strong> ").append(echapperHtml(etablissement)).append("<br>");
        sb.append("<strong>Catégorie :</strong> ").append(echapperHtml(ticket.category != null ? ticket.category : "—")).append("<br>");
        sb.append("<strong>Ticket ENT :</strong> n° ").append(ticket.id.get()).append("</p>");
        if (ticket.attachments != null && !ticket.attachments.isEmpty()) {
            sb.append("<p><em>Pièces jointes à consulter dans l'ENT (non transmises à GLPI) :</em> ");
            for (int i = 0; i < ticket.attachments.size(); i++) {
                sb.append(i > 0 ? ", " : "").append(echapperHtml(ticket.attachments.get(i).name));
            }
            sb.append("</p>");
        }
        sb.append("<hr>");
        String description = ticket.description != null ? ticket.description : "";
        sb.append("<p>").append(echapperHtml(description).replace("\n", "<br>")).append("</p>");
        return sb.toString();
    }

    /** Corps de la création : « input » avec le titre et le contenu. */
    public static JsonObject corpsCreation(String titre, String contenu) {
        return new JsonObject().put("input", new JsonObject()
                .put("name", titre != null && !titre.isEmpty() ? titre : "(sans titre)")
                .put("content", contenu));
    }

    /**
     * Corps d'un suivi. « itemtype » et « items_id » sont obligatoires : sans eux GLPI répond « You don't have permission »,
     * même à un super-administrateur (constaté le 29/12/2026).
     */
    public static JsonObject corpsSuivi(long idTicketGlpi, String contenu) {
        return new JsonObject().put("input", new JsonObject()
                .put("itemtype", "Ticket")
                .put("items_id", idTicketGlpi)
                .put("content", contenu));
    }

    /** Texte d'un commentaire de l'ENT transmis à GLPI : l'auteur est nommé en tête. */
    public static String contenuSuivi(Comment comment) {
        String texte = echapperHtml(comment.content).replace("\n", "<br>");
        return comment.ownerName != null ? "<p><strong>" + echapperHtml(comment.ownerName) + " :</strong></p><p>" + texte + "</p>"
                : "<p>" + texte + "</p>";
    }

    // ------------------------------------------------------------------ appels HTTP

    /** Réponse d'un appel à GLPI : code HTTP et corps lu comme texte. */
    private static final class Reponse {
        final int code;
        final String corps;
        Reponse(int code, String corps) { this.code = code; this.corps = corps; }
        JsonObject json() {
            try { return new JsonObject(corps); } catch (RuntimeException e) { return new JsonObject(); }
        }
    }

    private Future<Reponse> envoyer(HttpMethod methode, String uri, String session, JsonObject corps) {
        Promise<Reponse> promesse = Promise.promise();
        RequestOptions options = new RequestOptions().setMethod(methode).setURI(cheminApi + uri)
                .addHeader("App-Token", appToken)
                .addHeader(HttpHeaders.CONTENT_TYPE, "application/json");
        if (session != null) {
            options.addHeader("Session-Token", session);
        } else {
            options.addHeader(HttpHeaders.AUTHORIZATION, "user_token " + userToken);
        }
        glpiClient.request(options)
                .flatMap(req -> corps != null ? req.send(corps.encode()) : req.send())
                .onSuccess(rep -> rep.bodyHandler(data -> promesse.complete(new Reponse(rep.statusCode(), data.toString()))))
                .onFailure(promesse::fail);
        return promesse.future();
    }

    private Future<String> ouvrirSession() {
        return envoyer(HttpMethod.GET, "/initSession", null, null).compose(rep -> {
            String jeton = rep.json().getString("session_token");
            if (rep.code != 200 || jeton == null) {
                // Le corps d'erreur de GLPI ne contient pas de secret : il est journalisé pour le diagnostic.
                log.error("[Support] GLPI : ouverture de session refusée (" + rep.code + ") : " + rep.corps);
                return Future.failedFuture("support.escalation.glpi.error.session");
            }
            sessionToken.set(jeton);
            return Future.succeededFuture(jeton);
        });
    }

    /** Appel avec session : ouverte si besoin, renouvelée une fois si GLPI la refuse (401). */
    private Future<Reponse> appeler(HttpMethod methode, String uri, JsonObject corps) {
        String courant = sessionToken.get();
        Future<String> session = courant != null ? Future.succeededFuture(courant) : ouvrirSession();
        return session.compose(jeton -> envoyer(methode, uri, jeton, corps)).compose(rep -> {
            if (rep.code != 401) {
                return Future.succeededFuture(rep);
            }
            sessionToken.set(null);
            return ouvrirSession().compose(jeton -> envoyer(methode, uri, jeton, corps));
        });
    }

    // ------------------------------------------------------------------ escalateTicket

    @Override
    public void escalateTicket(HttpServerRequest request, Ticket ticket, UserInfos user, Issue issue,
                               Handler<Either<String, Issue>> handler) {
        if (issue != null && issue.id.get() != null) {
            log.error("[Support] GLPI : le ticket " + ticket.id.get() + " est déjà transmis (demande " + issue.id.get() + ")");
            handler.handle(new Either.Left<>("support.escalation.glpi.error.issue.exists"));
            return;
        }
        String auteur = ticket.ownerName != null ? ticket.ownerName : (user != null ? user.getUsername() : "Inconnu");
        String schoolId = ticket.schoolId != null ? ticket.schoolId : "";

        libelleEtablissement(schoolId)
                .compose(etablissement -> appeler(HttpMethod.POST, "/Ticket",
                        corpsCreation(ticket.subject, contenuTicket(ticket, auteur, etablissement))))
                .compose(rep -> {
                    Long id = rep.json().getLong("id");
                    if (rep.code != 201 || id == null) {
                        log.error("[Support] GLPI : création refusée (" + rep.code + ") : " + rep.corps);
                        return Future.failedFuture("support.escalation.glpi.error.issue.creation");
                    }
                    return Future.succeededFuture(id);
                })
                .compose(id -> lireTicket(id).recover(err -> {
                    // Le ticket existe côté GLPI : mieux vaut le retenir sans contenu que le perdre et le recréer au prochain essai.
                    log.warn("[Support] GLPI : ticket " + id + " créé mais relecture impossible : " + err.getMessage());
                    return Future.succeededFuture(new Issue(id, BugTracker.GLPI, new JsonObject().put("id", id)));
                }))
                .onSuccess(glpiIssue -> {
                    glpiIssue.attachments = ticket.attachments;
                    handler.handle(new Either.Right<>(glpiIssue));
                })
                .onFailure(err -> {
                    log.error("[Support] GLPI : échec de la transmission du ticket " + ticket.id.get(), err);
                    handler.handle(new Either.Left<>(err.getMessage()));
                });
    }

    private Future<String> libelleEtablissement(String schoolId) {
        if (schoolId == null || schoolId.isEmpty()) {
            return Future.succeededFuture("—");
        }
        Promise<String> promesse = Promise.promise();
        Neo4j.getInstance().execute("MATCH (s:Structure {id: $id}) RETURN s.name AS name, s.UAI AS uai",
                new JsonObject().put("id", schoolId), msg -> {
                    JsonArray resultat = msg.body().getJsonArray("result");
                    if (resultat != null && !resultat.isEmpty()) {
                        JsonObject ligne = resultat.getJsonObject(0);
                        String nom = ligne.getString("name") != null ? ligne.getString("name") : schoolId;
                        String uai = ligne.getString("uai");
                        promesse.complete(uai != null && !uai.isEmpty() ? nom + " (" + uai + ")" : nom);
                    } else {
                        promesse.complete(schoolId);
                    }
                });
        return promesse.future();
    }

    // ------------------------------------------------------------------ getIssue

    private Future<Issue> lireTicket(long id) {
        return appeler(HttpMethod.GET, "/Ticket/" + id, null).compose(rep -> {
            JsonObject contenu = rep.json();
            if (rep.code != 200 || contenu.getLong("id") == null) {
                log.error("[Support] GLPI : lecture du ticket " + id + " refusée (" + rep.code + ") : " + rep.corps);
                return Future.failedFuture("support.escalation.glpi.error.issue.get");
            }
            return Future.succeededFuture(new Issue(contenu.getLong("id"), BugTracker.GLPI, contenu));
        });
    }

    @Override
    public void getIssue(Number issueId, Handler<Either<String, Issue>> handler) {
        lireTicket(issueId.longValue())
                .onSuccess(i -> handler.handle(new Either.Right<>(i)))
                .onFailure(t -> handler.handle(new Either.Left<>(t.getMessage())));
    }

    // ------------------------------------------------------------------ commentIssue

    @Override
    public void commentIssue(Number issueId, Comment comment, Handler<Either<String, Void>> handler) {
        if (issueId == null || comment == null) {
            handler.handle(new Either.Left<>("support.escalation.glpi.error.comment.invalid"));
            return;
        }
        appeler(HttpMethod.POST, "/Ticket/" + issueId.longValue() + "/ITILFollowup",
                corpsSuivi(issueId.longValue(), contenuSuivi(comment)))
                .onSuccess(rep -> {
                    if (rep.code != 201) {
                        log.error("[Support] GLPI : suivi refusé (" + rep.code + ") : " + rep.corps);
                        handler.handle(new Either.Left<>("support.escalation.glpi.error.comment.creation"));
                    } else {
                        handler.handle(new Either.Right<>(null));
                    }
                })
                .onFailure(t -> {
                    log.error("[Support] GLPI : requête de suivi en échec", t);
                    handler.handle(new Either.Left<>("support.escalation.glpi.error.comment.request"));
                });
    }

    // ------------------------------------------------------------------ pièces jointes (lot suivant)

    @Override
    public void syncAttachments(String ticketId, List<Attachment> attachments,
                                Handler<Either<String, Id<Issue, Long>>> handler) {
        // Premier lot : les pièces jointes ne sont pas transmises à GLPI (elles restent consultables dans l'ENT ;
        // le contenu du ticket le dit). On renvoie le numéro de la demande pour que la suite du traitement continue.
        ticketServiceSql.getIssue(ticketId, res -> {
            if (res.isLeft()) {
                handler.handle(new Either.Left<>(res.left().getValue()));
            } else {
                log.info("[Support] GLPI : pièces jointes du ticket " + ticketId + " non transmises (non pris en charge)");
                handler.handle(new Either.Right<>(res.right().getValue().id));
            }
        });
    }

    // ------------------------------------------------------------------ événements reçus (non pris en charge)

    @Override
    public void updateTicketFromBugTracker(Message<JsonObject> message, Handler<Either<String, JsonObject>> handler) {
        // GLPI n'envoie pas d'événement à l'ENT : l'état se relit (refreshTicketFromBugTracker).
        handler.handle(new Either.Right<>(new JsonObject().put("status", "ignored")));
    }

    // ------------------------------------------------------------------ refreshTicketFromBugTracker

    @Override
    public void refreshTicketFromBugTracker(Number issueId, Handler<Either<String, Void>> handler) {
        lireTicket(issueId.longValue()).onSuccess(issue -> {
            JsonObject glpi = issue.getContent();
            String dateModif = glpi.getString("date_mod", "");
            TicketStatus statut = statutEnt(glpi.getInteger("status", 1));
            ticketServiceSql.getTicketIdAndSchoolId(issueId, res -> {
                if (res.isLeft()) {
                    handler.handle(new Either.Left<>(res.left().getValue()));
                    return;
                }
                Ticket ticket = res.right().getValue();
                ticketServiceSql.updateTicketIssueUpdateDateAndStatus(ticket.id.get().longValue(), dateModif,
                        (long) statut.status(), maj -> {
                            if (maj.isLeft()) {
                                handler.handle(new Either.Left<>(maj.left().getValue()));
                            } else {
                                handler.handle(new Either.Right<>(null));
                            }
                        });
            });
        }).onFailure(t -> handler.handle(new Either.Left<>(t.getMessage())));
    }
}
