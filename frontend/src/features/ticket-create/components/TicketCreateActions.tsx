import { Button, Flex } from '@open-ent/react';
import { IconSave } from '@open-ent/react/icons';
import { useCanEscalate } from '~/hooks/useCanEscalate';
import { useI18n } from '~/hooks/usei18n';

type TicketCreateActionsProps = {
  isValid: boolean;
  isPending: boolean;
  schoolId?: string;
  onSubmit: () => void;
  onSubmitAndEscalate: () => void;
  onCancelClick: () => void;
};

export function TicketCreateActions({
  isValid,
  isPending,
  schoolId,
  onSubmit,
  onSubmitAndEscalate,
  onCancelClick,
}: TicketCreateActionsProps) {
  const { t } = useI18n();
  const canEscalate = useCanEscalate(schoolId);

  return (
    <Flex direction="row" gap="8" justify="end">
      <Button
        type="button"
        variant="ghost"
        disabled={isPending}
        onClick={onCancelClick}
      >
        {t('support.ticket.cancel')}
      </Button>

      <Button
        type="button"
        variant="outline"
        leftIcon={<IconSave />}
        disabled={!isValid || isPending}
        onClick={onSubmit}
      >
        {t('support.ticket.action.create')}
      </Button>

      {canEscalate && (
        <Button
          type="button"
          disabled={!isValid || isPending}
          onClick={onSubmitAndEscalate}
        >
          {t('support.ticket.action.create.and.escalate')}
        </Button>
      )}
    </Flex>
  );
}
