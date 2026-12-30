-- Outil d'assistance choisi par établissement. Sans ligne : l'outil de la plateforme (bug-tracker-name).
-- « tool » : clé d'un outil (ex. « GLPI », « GLPI-BRETAGNE ») ou « NONE » (tickets gardés dans l'ENT).
CREATE TABLE IF NOT EXISTS support.structure_tool (
    structure_id VARCHAR(36) PRIMARY KEY,
    tool VARCHAR(32) NOT NULL,
    author_id VARCHAR(36) NOT NULL,
    author_name VARCHAR(255),
    modified TIMESTAMP NOT NULL DEFAULT timezone('UTC', NOW())
);

-- Une pièce jointe est identifiée par son numéro ET son outil : la pièce 5 de GitHub n'est pas la pièce 5 de GLPI.
-- Avec l'ancienne clé (le numéro seul), support.merge_attachment_* bouclait sans fin sur un numéro déjà pris par un autre outil.
ALTER TABLE support.bug_tracker_attachments DROP CONSTRAINT IF EXISTS bug_tracker_attachments_pkey;
CREATE UNIQUE INDEX IF NOT EXISTS bug_tracker_attachments_id_tool_idx
    ON support.bug_tracker_attachments (id, (coalesce(bugtracker, '')));
