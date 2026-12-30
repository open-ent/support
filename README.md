# À propos de l'application Support

* Licence : [AGPL v3](http://www.gnu.org/licenses/agpl.txt) - Copyright Région Hauts-de-France (ex Picardie), Département de l'Essonne, Région Nouvelle Aquitaine (ex Poitou-Charentes), Edifice
* Développeur(s) : ATOS, Edifice, CGI
* Financeur(s) : Région Hauts-de-France (ex Picardie), Département de l'Essonne, Région Nouvelle Aquitaine (ex Poitou-Charentes), Edifice
* Description : Application de gestion de tickets support internes à l'ENT avec gestion de l'escalade vers un service tiers comme Redmine ou Zendesk. L'application permet à un utilisateur d'ouvrir et de suivre un ticket de support sur l'ENT. Un gestionnaire peut prendre en charge le ticket de support, le traiter ou l'escalader au support de niveau 2/3 directement dans l'ENT. Le ticket est alors transféré vers un service tiers automatiquement.

## Déployer dans ent-core
<pre>
		gradle clean install
</pre>

# Présentation du module

## Fonctionnalités

Aide & Support permet de signaler une difficulté ou un problème d'utilisation de l'ENT aux administrateurs de l'établissement.

Il met en œuvre un comportement de recherche sur le sujet et la description des demandes.

## Configuration
Contenu du fichier deployment/support/conf.json.template :
  
   {
      "name": "net.atos~support~1.1-SNAPSHOT",
      "config": {
        "main" : "net.atos.entng.support.Support",
        "port" : 8027,
        "sql" : true,
        "mongodb" : true,
        "neo4j" : true,
        "app-name" : "Aide et support",
        "app-address" : "/support",
        "app-displayName": "support",
        "app-icon" : "support-large",
        "host": "${host}",
        "ssl" : $ssl,
        "auto-redeploy": false,
        "userbook-host": "${host}",
        "integration-mode" : "HTTP",
        "mode" : "${mode}",
        "activate-escalation" : $activateEscalation,
        "bug-tracker-name" : "$SupportBugTrackername",
        "bug-tracker-host" : "support.web-education.net",
        "bug-tracker-port" : 80,
        "bug-tracker-api-key" : "f8ffdbfb0ee9bae2448713d70172b7df0142d270",
        "bug-tracker-projectid" : 39,
        "bug-tracker-resolved-statusid" : 3,
        "bug-tracker-closed-statusid" : 5,
        "escalation-httpclient-maxpoolsize" : 16,
        "escalation-httpclient-keepalive" : false,
        "escalation-httpclient-tryusecompression" : true,
        <% if (SupportBugTrackername != null && "PIVOT".equals(SupportBugTrackername)) { %>
            "user-iws-id" : "$SupportUserIwsId",
            "user-iws-name" : "$SupportUserIwsName",
		<% } %>
        "refresh-period" : 15,
      <% if (swiftUri != null && !swiftUri.trim().isEmpty()) { %>
          "swift" : {
              "uri" : "${swiftUri}",
              "container" : "${swiftContainer}",
              "user" : "${swiftUser}",
              "key" : "${swiftKey}"
          }
      <% } else { %>
            "gridfs-address" : "wse.gridfs.persistor"
      <% } %>
      }
    }

Les paramètres spécifiques à l'application support sont les suivants :

        "activate-escalation" : booléen permettant d'activer / de désactiver l'escalade vers un outil de ticketing externe
        
        Si l'escalade est activée, les paramètres suivants sont nécessaires.
                
        "bug-tracker-name" : "Nom de l'outil de ticketing externelié au module. Les valeurs possibles sont  REDMINE  ou PIVOT"
        
Selon le bugtracker paramètré ci dessus, les paramètres suivants sont nécessaires         

REDMINE : 

        "bug-tracker-host" : hostname du serveur hébergeant Redmine
        "bug-tracker-port" : port du serveur hébergeant Redmine
        "bug-tracker-api-key" : clé associée au compte Redmine utilisé pour l'escalade. Elle permet de faire des appels REST. Cf http://www.redmine.org/projects/redmine/wiki/Rest_api#Authentication
        "bug-tracker-projectid" : identifiant du projet Redmine
        "bug-tracker-resolved-statusid" : entier correspondant au statut "Résolu" dans Redmine
        "bug-tracker-closed-statusid" : entier correspondant au statut "Fermé" dans Redmine
        "refresh-period" : période de rafraîchissement en minutes. L'ENT récupère les données de Redmine et les sauvegarde toutes les "refresh-period" minutes

        "escalation-httpclient-maxpoolsize" : paramètre "maxpoolsize" du client HTTP vert.x utilisé par le module Support pour communiquer avec Redmine en REST
        "escalation-httpclient-keepalive" : paramètre "keepalive" du client HTTP vert.x utilisé par le module Support pour communiquer avec Redmine en REST
        "escalation-httpclient-tryusecompression" : paramètre "tryusecompression" du client HTTP Vert.x utilisé par le module Support pour communiquer avec Redmine en REST

        Se reporter à la javadoc du client HTTP vert.x pour le détail des paramètres : http://vertx.io/api/java/org/vertx/java/core/http/HttpClient.html

PIVOT : outil de ticketing IWS (ISILOG)

        "user-iws-id" : "0 ou identifiant d'un compte dans l'annuaire apparaissant sur les commentaires sur les tickets provnant de IWS",
		"user-iws-name" : "Nom de l'utilisateur affiché pour les commentaires sur les tickets en provenance de IWS",

        IWS nécessite d'avoir installer le module NG supplémentaire SupportPivot.

Plusieurs outils d'assistance, choisis par établissement : l'outil par défaut reste "bug-tracker-name" ; les autres s'ajoutent dans "support-tools"

        Exemple (ent-core.yaml), GitHub par défaut, un GLPI commun et le GLPI propre à une collectivité :
          activate-escalation: true
          bug-tracker-name: GITHUB
          support-tools:
            - type: GLPI                  # clé = type quand elle est absente : ici "GLPI"
              label: "GLPI"
              glpi-url: "https://glpi.ent-scolaire.fr"
              glpi-app-token: "${GLPI_APP_TOKEN}"
              glpi-user-token: "${GLPI_USER_TOKEN}"
            - key: GLPI-BRETAGNE          # second outil du même type : clé obligatoire, 32 caractères au plus, A-Z 0-9 _ -
              type: GLPI
              label: "GLPI Bretagne"
              glpi-url: "https://glpi.bretagne.exemple.fr"
              glpi-app-token: "${GLPI_BRETAGNE_APP_TOKEN}"
              glpi-user-token: "${GLPI_BRETAGNE_USER_TOKEN}"

        Règles :
          - ne jamais changer la clé d'un outil en service : elle est enregistrée avec chaque ticket transmis ;
          - seul GLPI peut avoir un second outil du même type ; il doit porter toute sa connexion, sinon il est ignoré et signalé au journal ;
          - PIVOT ne peut pas être ajouté dans "support-tools" (seulement comme "bug-tracker-name") ;
          - un ticket suit l'outil de son établissement ; déjà transmis, il reste suivi dans l'outil qui l'a reçu ;
          - outil retiré de la configuration mais encore choisi : la transmission est refusée, le ticket ne part pas ailleurs.

        Choix d'un établissement (super-administrateur seul) :
          GET /support/structures/:structureId/tool : choix, outils disponibles, tickets encore ouverts par outil (aucun secret renvoyé)
          PUT /support/structures/:structureId/tool avec {"tool": "GLPI"}, "NONE" (tickets gardés dans l'ENT) ou "DEFAULT" (outil de la plateforme)
          GET /support/escalation?structureId=... : faux si l'établissement ne transmet à aucun outil

GLPI : outil de ticketing libre, atteint par son interface de programmation historique (`/apirest.php`)

        "bug-tracker-name" : "GLPI"
        "glpi-url" : adresse publique de GLPI, par exemple https://glpi.ent-scolaire.fr
        "glpi-app-token" : jeton d'application du client d'API de GLPI (secret : à passer par une variable, jamais dans un fichier versionné)
        "glpi-user-token" : jeton d'API du compte de service GLPI (secret ; le profil "Self-Service" suffit)
        "glpi-timezone" : fuseau des dates de GLPI, qui les écrit sans fuseau (défaut UTC ; exemple Europe/Paris)
        "glpi-refresh-period" : période de relecture en minutes (repli sur "refresh-period", défaut 15, 0 = pas de relecture)

        Exemple (ent-core.yaml) :
          activate-escalation: true
          bug-tracker-name: GLPI
          glpi-url: "https://glpi.ent-scolaire.fr"
          glpi-app-token: "${GLPI_APP_TOKEN}"
          glpi-user-token: "${GLPI_USER_TOKEN}"

        Prérequis côté GLPI (voir open-ent-mods/helm/glpi/README.md) : interface historique activée, "connexion avec un jeton externe" activée,
        client d'API, compte de service avec ses deux jetons (script open-ent-mods/services/glpi/glpi-compte-service.sh).

        Ce que fait l'escalade vers GLPI :
          - transmettre un ticket (titre, auteur, établissement, catégorie, description, pièces jointes envoyées comme documents du ticket) ;
          - transmettre les commentaires ajoutés ensuite (suivis du ticket) ;
          - relire à intervalle régulier les tickets modifiés dans GLPI : statut et date du ticket de l'ENT mis à jour, réponses de l'équipe
            d'assistance ajoutées à l'historique du ticket (les suivis du compte de service lui-même ne sont pas renvoyés) ;
          - aucun événement n'est envoyé par GLPI à l'ENT : tout passe par la relecture ; une réponse peut donc apparaître jusqu'à "glpi-refresh-period" minutes plus tard.

        Correspondance des statuts (GLPI vers ENT) :
          1 Nouveau, 2 et 3 En cours -> Ouvert ; 4 En attente -> En attente ; 5 Résolu -> Résolu ; 6 Clos -> Fermé ; valeur inconnue -> Ouvert.
          Un ticket "En attente" côté ENT (réponse de l'utilisateur attendue) le reste tant que GLPI le dit simplement en cours.

        Limites : le profil "Self-Service" ne peut pas supprimer un ticket dans GLPI ; l'ENT n'en supprime donc jamais. Le suivi d'un ticket exige les champs
        "itemtype" et "items_id" (renseignés par le module). Une réponse écrite dans GLPI à la seconde exacte de la dernière relecture peut être manquée.

