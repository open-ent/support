package net.atos.entng.support.services.impl;

import fr.wseduc.webutils.Either;
import fr.wseduc.webutils.Server;
import io.vertx.core.Future;
import io.vertx.core.buffer.Buffer;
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
import net.atos.entng.support.enums.TicketHisto;
import net.atos.entng.support.enums.TicketStatus;
import net.atos.entng.support.services.EscalationService;
import net.atos.entng.support.services.TicketServiceSql;
import net.atos.entng.support.services.UserService;
import org.entcore.common.bus.WorkspaceHelper;
import org.entcore.common.neo4j.Neo4j;
import org.entcore.common.remote.RemoteClient;
import org.entcore.common.storage.Storage;
import org.entcore.common.user.UserInfos;
import org.entcore.common.utils.Id;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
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
 * Fonctions : transmettre un ticket, le relire, le commenter, rafraîchir son état, transmettre les pièces jointes
 * (documents GLPI liés au ticket) et relire à intervalle régulier les tickets modifiés dans GLPI (état + réponses de l'équipe
 * d'assistance, reportées dans l'historique du ticket de l'ENT). Pas d'événement envoyé par GLPI : tout passe par la relecture.
 * <p>
 * Autres réglages : {@code glpi-refresh-period} (minutes, repli sur {@code refresh-period}, défaut 15, 0 = pas de relecture),
 * {@code glpi-timezone} (fuseau des dates de GLPI, défaut UTC : GLPI écrit ses dates sans fuseau).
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
    private final WorkspaceHelper wksHelper;
    private final ZoneId fuseauGlpi;
    /** Numéro GLPI du compte de service, lu une fois : ses propres suivis ne sont pas renvoyés dans l'historique de l'ENT. */
    private final AtomicReference<Long> idCompteService = new AtomicReference<>();
    /** Date (format GLPI) à partir de laquelle relire les tickets modifiés ; avancée à chaque relecture réussie. */
    private final AtomicReference<String> derniereLecture = new AtomicReference<>();
    private final AtomicBoolean relectureEnCours = new AtomicBoolean(false);

    public EscalationServiceGlpiImpl(Vertx vertx, JsonObject config, TicketServiceSql ts,
                                     UserService us, Storage storage) {
        this.ticketServiceSql = ts;
        this.userService = us;
        this.storage = storage;
        this.wksHelper = new WorkspaceHelper(Server.getEventBus(vertx), storage);
        this.fuseauGlpi = ZoneId.of(config.getString("glpi-timezone", "UTC"));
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
        demarrerRelecturePeriodique(vertx, config);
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
            sb.append("<p><em>Pièces jointes du ticket de l'ENT :</em> ");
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

    private static final DateTimeFormatter FORMAT_GLPI = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /**
     * Convertit une date de GLPI en date ISO UTC attendue par {@code updateTicketIssueUpdateDateAndStatus}.
     * GLPI écrit « 2026-12-29 09:35:47 » sans fuseau ; la méthode de l'ENT lit « 2026-12-29T09:35:47Z » et lèverait une erreur sinon.
     * Exemple : « 2026-12-29 10:35:47 » en fuseau Europe/Paris donne « 2026-12-29T09:35:47Z ». Date absente ou illisible : null.
     */
    public static String dateIso(String dateGlpi, ZoneId fuseau) {
        if (dateGlpi == null || dateGlpi.trim().isEmpty()) {
            return null;
        }
        try {
            LocalDateTime local = LocalDateTime.parse(dateGlpi.trim(), FORMAT_GLPI);
            return local.atZone(fuseau).withZoneSameInstant(ZoneOffset.UTC)
                    .format(DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'"));
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * Statut du ticket de l'ENT après lecture de GLPI. Un ticket « En attente » côté ENT (la réponse de l'utilisateur est attendue)
     * le reste tant que GLPI le dit simplement en cours : sinon chaque relecture le rouvrirait (même règle que Zendesk).
     */
    public static TicketStatus statutSynchronise(TicketStatus actuel, int statutGlpi) {
        TicketStatus glpi = statutEnt(statutGlpi);
        return actuel == TicketStatus.WAITING && glpi == TicketStatus.OPENED ? TicketStatus.WAITING : glpi;
    }

    /**
     * Texte lisible d'un contenu GLPI. L'interface renvoie le HTML déjà échappé (« &amp;lt;p&amp;gt;Bonjour&amp;lt;/p&amp;gt; ») :
     * il faut le décoder, retirer les balises, puis décoder le texte restant.
     * Exemple : « &amp;lt;p&amp;gt;Merci &amp;amp;amp; à bientôt&amp;lt;/p&amp;gt; » donne « Merci &amp; à bientôt ».
     */
    public static String htmlVersTexte(String html) {
        if (html == null) {
            return "";
        }
        String t = decoderEntites(html);
        t = t.replaceAll("(?i)<br\\s*/?>", "\n").replaceAll("(?i)</p>", "\n").replaceAll("<[^>]*>", "");
        return decoderEntites(t).trim();
    }

    private static String decoderEntites(String t) {
        return t.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&#039;", "'")
                .replace("&#39;", "'").replace("&nbsp;", " ").replace("&amp;", "&");
    }

    /**
     * Adresse de recherche des tickets modifiés après une date, avec leurs numéros de colonne GLPI :
     * 2 = numéro, 12 = statut, 19 = dernière modification. Tri par date croissante, 200 résultats au plus.
     */
    public static String urlRechercheModifies(String depuis) {
        String valeur = URLEncoder.encode(depuis, StandardCharsets.UTF_8).replace("+", "%20");
        return "/search/Ticket?criteria%5B0%5D%5Bfield%5D=19&criteria%5B0%5D%5Bsearchtype%5D=morethan"
                + "&criteria%5B0%5D%5Bvalue%5D=" + valeur
                + "&forcedisplay%5B0%5D=2&forcedisplay%5B1%5D=12&forcedisplay%5B2%5D=19"
                + "&sort=19&order=ASC&range=0-199";
    }

    /** Lignes utiles d'une réponse de recherche : {@code {id, status, date_mod}} (réponse vide ou sans « data » : liste vide). */
    public static List<JsonObject> lignesRecherche(JsonObject reponse) {
        List<JsonObject> lignes = new ArrayList<>();
        JsonArray data = reponse == null ? null : reponse.getJsonArray("data");
        if (data == null) {
            return lignes;
        }
        for (int i = 0; i < data.size(); i++) {
            JsonObject l = data.getJsonObject(i);
            Object id = l.getValue("2");
            Object statut = l.getValue("12");
            if (id == null) {
                continue;
            }
            lignes.add(new JsonObject()
                    .put("id", Long.parseLong(id.toString()))
                    .put("status", statut == null ? 1 : Integer.parseInt(statut.toString()))
                    .put("date_mod", l.getString("19", "")));
        }
        return lignes;
    }

    /**
     * Corps multipart de l'envoi d'un document (GLPI : une partie « uploadManifest » JSON et une partie « filename[0] » fichier).
     * « itemtype » et « items_id » demandent à GLPI de lier directement le document au ticket.
     */
    public static Buffer corpsMultipart(String frontiere, String nom, String typeMime, byte[] contenu, long idTicket) {
        String manifeste = new JsonObject().put("input", new JsonObject()
                .put("name", nom).put("_filename", new JsonArray().add(nom))
                .put("itemtype", "Ticket").put("items_id", idTicket)).encode();
        String nomSur = nom.replace("\"", "_").replace("\r", "_").replace("\n", "_");
        Buffer b = Buffer.buffer();
        b.appendString("--" + frontiere + "\r\nContent-Disposition: form-data; name=\"uploadManifest\"\r\n"
                + "Content-Type: application/json\r\n\r\n" + manifeste + "\r\n");
        b.appendString("--" + frontiere + "\r\nContent-Disposition: form-data; name=\"filename[0]\"; filename=\"" + nomSur + "\"\r\n"
                + "Content-Type: " + (typeMime == null || typeMime.isEmpty() ? "application/octet-stream" : typeMime) + "\r\n\r\n");
        b.appendBytes(contenu);
        b.appendString("\r\n--" + frontiere + "--\r\n");
        return b;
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

    /** Envoi d'un fichier : même principe que {@link #appeler}, corps multipart. */
    private Future<Reponse> envoyerFichier(String nom, String typeMime, byte[] contenu, long idTicket) {
        final String frontiere = "----EntSupport" + System.nanoTime();
        final Buffer corps = corpsMultipart(frontiere, nom, typeMime, contenu, idTicket);
        java.util.function.Function<String, Future<Reponse>> envoi = jeton -> {
            Promise<Reponse> promesse = Promise.promise();
            RequestOptions options = new RequestOptions().setMethod(HttpMethod.POST).setURI(cheminApi + "/Document")
                    .addHeader("App-Token", appToken).addHeader("Session-Token", jeton)
                    .addHeader(HttpHeaders.CONTENT_TYPE, "multipart/form-data; boundary=" + frontiere);
            glpiClient.request(options).flatMap(req -> req.send(corps))
                    .onSuccess(rep -> rep.bodyHandler(data -> promesse.complete(new Reponse(rep.statusCode(), data.toString()))))
                    .onFailure(promesse::fail);
            return promesse.future();
        };
        String courant = sessionToken.get();
        Future<String> session = courant != null ? Future.succeededFuture(courant) : ouvrirSession();
        return session.compose(envoi).compose(rep -> {
            if (rep.code != 401) {
                return Future.succeededFuture(rep);
            }
            sessionToken.set(null);
            return ouvrirSession().compose(envoi);
        });
    }

    // ------------------------------------------------------------------ pièces jointes

    /** Envoie une pièce jointe de l'ENT vers GLPI ; renvoie le numéro du document GLPI créé. */
    private Future<Long> televerser(Attachment piece, long idTicket) {
        if (piece == null || piece.documentId == null) {
            return Future.failedFuture("support.escalation.glpi.error.upload.invalid");
        }
        Promise<WorkspaceHelper.Document> lecture = Promise.promise();
        wksHelper.readDocument(piece.documentId, fichier -> {
            if (fichier == null) {
                lecture.fail("support.escalation.glpi.error.upload.empty.file");
            } else {
                lecture.complete(fichier);
            }
        });
        return lecture.future().compose(fichier -> {
            Buffer data = fichier.getData();
            if (data == null || data.length() == 0) {
                return Future.failedFuture("support.escalation.glpi.error.upload.empty");
            }
            JsonObject doc = fichier.getDocument();
            String nom = doc.getString("name", piece.name != null ? piece.name : "piece-jointe");
            return televerserOctets(nom, doc.getJsonObject("metadata", new JsonObject()).getString("content-type"),
                    data.getBytes(), idTicket);
        }).onSuccess(idDocument -> piece.bugTrackerId = idDocument);
    }

    /** Partie testable de l'envoi : le fichier est déjà en mémoire. */
    public Future<Long> televerserOctets(String nom, String typeMime, byte[] contenu, long idTicket) {
        return envoyerFichier(nom, typeMime, contenu, idTicket).compose(rep -> {
            Long id = rep.json().getLong("id");
            if (rep.code != 201 || id == null) {
                log.error("[Support] GLPI : envoi du document refusé (" + rep.code + ") : " + rep.corps);
                return Future.failedFuture("support.escalation.glpi.error.upload.request");
            }
            return Future.succeededFuture(id);
        });
    }

    /** Envoie toutes les pièces ; une pièce en échec n'arrête pas les autres ni l'escalade (elle est journalisée). */
    private Future<Void> televerserToutes(List<Attachment> pieces, long idTicket) {
        Future<Void> suite = Future.succeededFuture();
        for (Attachment p : pieces) {
            suite = suite.compose(v -> televerser(p, idTicket).<Void>map(id -> null).recover(err -> {
                log.warn("[Support] GLPI : pièce jointe « " + p.name + " » non transmise : " + err.getMessage());
                return Future.succeededFuture();
            }));
        }
        return suite;
    }

    // ------------------------------------------------------------------ relecture périodique

    private void demarrerRelecturePeriodique(Vertx vertx, JsonObject config) {
        final long minutes = config.getLong("glpi-refresh-period", config.getLong("refresh-period", 15L));
        if (minutes <= 0 || ticketServiceSql == null) {
            log.info("[Support] GLPI : relecture périodique désactivée");
            return;
        }
        final long delai = TimeUnit.MILLISECONDS.convert(minutes, TimeUnit.MINUTES);
        log.info("[Support] GLPI : relecture des tickets modifiés toutes les " + minutes + " minutes");
        // Point de départ : la dernière modification déjà connue de l'ENT ; à défaut, il y a une période.
        ticketServiceSql.getLastIssuesUpdate(res -> {
            String depart = res.isRight() ? res.right().getValue() : null;
            if (depart == null || depart.trim().isEmpty()) {
                depart = LocalDateTime.now(fuseauGlpi).minusMinutes(minutes).format(FORMAT_GLPI);
            }
            derniereLecture.set(depart);
            vertx.setPeriodic(delai, id -> relireTicketsModifies());
        });
    }

    /** Une relecture : tickets modifiés depuis la dernière, état et réponses reportés dans l'ENT. Jamais deux à la fois. */
    public Future<Integer> relireTicketsModifies() {
        if (!relectureEnCours.compareAndSet(false, true)) {
            return Future.succeededFuture(0);
        }
        final String depuis = derniereLecture.get();
        return appeler(HttpMethod.GET, urlRechercheModifies(depuis), null).compose(rep -> {
            if (rep.code != 200 && rep.code != 206) {
                log.error("[Support] GLPI : recherche des tickets modifiés refusée (" + rep.code + ") : " + rep.corps);
                return Future.<List<JsonObject>>failedFuture("support.escalation.glpi.error.search");
            }
            return Future.succeededFuture(lignesRecherche(rep.json()));
        }).compose(lignes -> {
            Future<Void> suite = Future.succeededFuture();
            String plusRecente = depuis;
            for (JsonObject ligne : lignes) {
                suite = suite.compose(v -> reporterDansEnt(ligne, depuis));
                if (ligne.getString("date_mod", "").compareTo(plusRecente) > 0) {
                    plusRecente = ligne.getString("date_mod");
                }
            }
            final String nouvelle = plusRecente;
            return suite.map(v -> {
                derniereLecture.set(nouvelle);
                return lignes.size();
            });
        }).onComplete(r -> {
            relectureEnCours.set(false);
            if (r.failed()) {
                log.error("[Support] GLPI : relecture périodique en échec : " + r.cause().getMessage());
            } else if (r.result() > 0) {
                log.info("[Support] GLPI : " + r.result() + " ticket(s) modifié(s) relu(s)");
            }
        });
    }

    /** Reporte dans l'ENT l'état d'un ticket GLPI modifié et ses nouvelles réponses. Un ticket inconnu de l'ENT est ignoré. */
    private Future<Void> reporterDansEnt(JsonObject ligne, String depuis) {
        final long idGlpi = ligne.getLong("id");
        final int statutGlpi = ligne.getInteger("status");
        Promise<Ticket> trouve = Promise.promise();
        ticketServiceSql.getTicketIdAndSchoolId(idGlpi, res -> {
            if (res.isLeft() || res.right().getValue() == null || res.right().getValue().id.get() == null) {
                trouve.complete(null);
            } else {
                trouve.complete(res.right().getValue());
            }
        });
        return trouve.future().compose(ticket -> {
            if (ticket == null) {
                return Future.<Void>succeededFuture();
            }
            final TicketStatus statut = statutSynchronise(ticket.status, statutGlpi);
            final String dateIso = dateIso(ligne.getString("date_mod"), fuseauGlpi);
            Promise<Void> maj = Promise.promise();
            if (dateIso == null) {
                maj.fail("support.escalation.glpi.error.date");
            } else {
                ticketServiceSql.updateTicketIssueUpdateDateAndStatus(ticket.id.get().longValue(), dateIso,
                        (long) statut.status(), m -> {
                            if (m.isLeft()) {
                                maj.fail(m.left().getValue());
                            } else {
                                maj.complete();
                            }
                        });
            }
            return maj.future().compose(v -> reporterSuivis(idGlpi, ticket.id.get().toString(), statut, depuis));
        });
    }

    /** Numéro GLPI du compte de service (lu une fois). */
    private Future<Long> monIdentifiant() {
        Long connu = idCompteService.get();
        if (connu != null) {
            return Future.succeededFuture(connu);
        }
        return appeler(HttpMethod.GET, "/getFullSession", null).map(rep -> {
            Long id = rep.json().getJsonObject("session", new JsonObject()).getLong("glpiID");
            if (id != null) {
                idCompteService.set(id);
            }
            return id == null ? -1L : id;
        });
    }

    /** Réponses ajoutées dans GLPI depuis la dernière relecture, hors celles du compte de service, ajoutées à l'historique. */
    private Future<Void> reporterSuivis(long idGlpi, String idTicketEnt, TicketStatus statut, String depuis) {
        return monIdentifiant().compose(moi ->
                appeler(HttpMethod.GET, "/Ticket/" + idGlpi + "/ITILFollowup?range=0-99", null).compose(rep -> {
                    if (rep.code != 200 && rep.code != 206) {
                        return Future.<Void>failedFuture("support.escalation.glpi.error.followups");
                    }
                    JsonArray suivis;
                    try {
                        suivis = new JsonArray(rep.corps);
                    } catch (RuntimeException e) {
                        suivis = new JsonArray();
                    }
                    Future<Void> suite = Future.succeededFuture();
                    for (int i = 0; i < suivis.size(); i++) {
                        JsonObject sv = suivis.getJsonObject(i);
                        boolean posterieur = sv.getString("date_creation", sv.getString("date", "")).compareTo(depuis) > 0;
                        boolean mien = sv.getLong("users_id", -2L).equals(moi);
                        if (!posterieur || mien) {
                            continue;
                        }
                        final String texte = "**Équipe d'assistance** (GLPI) :\n\n" + htmlVersTexte(sv.getString("content", ""));
                        suite = suite.compose(v -> {
                            Promise<Void> p = Promise.promise();
                            ticketServiceSql.createTicketHisto(idTicketEnt, texte, statut.status(), null,
                                    TicketHisto.REMOTE_COMMENT, h -> {
                                        if (h.isLeft()) {
                                            log.error("[Support] GLPI : historique non enregistré : " + h.left().getValue());
                                        }
                                        p.complete();
                                    });
                            return p.future();
                        });
                    }
                    return suite;
                }));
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
                .compose(glpiIssue -> {
                    if (ticket.attachments == null || ticket.attachments.isEmpty()) {
                        return Future.succeededFuture(glpiIssue);
                    }
                    // Une pièce non transmise ne bloque pas l'escalade : le ticket est créé, la pièce reste dans l'ENT.
                    return televerserToutes(ticket.attachments, glpiIssue.id.get()).map(v -> glpiIssue);
                })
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

    // ------------------------------------------------------------------ syncAttachments

    @Override
    public void syncAttachments(String ticketId, List<Attachment> attachments,
                                Handler<Either<String, Id<Issue, Long>>> handler) {
        ticketServiceSql.getIssue(ticketId, res -> {
            if (res.isLeft()) {
                handler.handle(new Either.Left<>(res.left().getValue()));
                return;
            }
            final Issue issue = res.right().getValue();
            List<Attachment> manquantes = new ArrayList<>();
            for (Attachment a : attachments) {
                if (issue.attachments.stream().noneMatch(e -> e.equals(a))) {
                    manquantes.add(a);
                }
            }
            if (manquantes.isEmpty()) {
                handler.handle(new Either.Right<>(issue.id));
                return;
            }
            televerserToutes(manquantes, issue.id.get())
                    .onSuccess(v -> handler.handle(new Either.Right<>(issue.id)))
                    .onFailure(t -> handler.handle(new Either.Left<>(t.getMessage())));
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
            // La méthode de l'ENT lit « 2026-12-29T09:35:47Z » : la date de GLPI doit être convertie, sans quoi elle lève une erreur.
            final String dateModif = dateIso(glpi.getString("date_mod"), fuseauGlpi);
            if (dateModif == null) {
                handler.handle(new Either.Left<>("support.escalation.glpi.error.date"));
                return;
            }
            ticketServiceSql.getTicketIdAndSchoolId(issueId, res -> {
                if (res.isLeft()) {
                    handler.handle(new Either.Left<>(res.left().getValue()));
                    return;
                }
                Ticket ticket = res.right().getValue();
                TicketStatus statut = statutSynchronise(ticket.status, glpi.getInteger("status", 1));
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
