import { useHasWorkflow } from '@open-ent/react';
import { useQueries } from '@tanstack/react-query';
import { isEscalationActivated } from '~/services/api';

/**
 * Droit de transmettre un ticket à l'outil d'assistance.
 * Avec un établissement, tient compte de son choix : exemple, un collège réglé sur « Aucun »
 * garde ses tickets dans l'ENT, le bouton « Transmettre » n'y est pas affiché.
 * Avec plusieurs (sélection dans la liste), un seul établissement sur « Aucun » suffit à le masquer.
 */
export function useCanEscalate(structures?: string | string[]): boolean {
  const escalateWorkflow = useHasWorkflow(
    'net.atos.entng.support.controllers.TicketController|escalateTicket',
  ) as boolean;

  const structureIds = [...new Set([structures ?? []].flat())].filter(Boolean);
  const answers = useQueries({
    queries: structureIds.map((structureId) => ({
      queryKey: ['escalation', structureId],
      queryFn: () => isEscalationActivated(structureId),
      enabled: !!escalateWorkflow,
    })),
  });

  return escalateWorkflow && answers.every(({ data }) => data !== false);
}
