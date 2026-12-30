import { useHasWorkflow } from '@open-ent/react';
import { useQuery } from '@tanstack/react-query';
import { isEscalationActivated } from '~/services/api';

/**
 * Droit de transmettre un ticket à l'outil d'assistance.
 * Avec un établissement, tient compte de son choix : exemple, un collège réglé sur « Aucun »
 * garde ses tickets dans l'ENT, le bouton « Transmettre » n'y est pas affiché.
 */
export function useCanEscalate(structureId?: string): boolean {
  const escalateWorkflow = useHasWorkflow(
    'net.atos.entng.support.controllers.TicketController|escalateTicket',
  ) as boolean;

  const { data: isActivated } = useQuery({
    queryKey: ['escalation', structureId],
    queryFn: () => isEscalationActivated(structureId!),
    enabled: !!structureId && !!escalateWorkflow,
  });

  return escalateWorkflow && isActivated !== false;
}
