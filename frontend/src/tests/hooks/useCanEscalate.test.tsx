import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { renderHook, waitFor } from '@testing-library/react';
import { ReactNode } from 'react';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { useCanEscalate } from '~/hooks/useCanEscalate';
import { isEscalationActivated } from '~/services/api';

let hasWorkflow = true;
vi.mock('@open-ent/react', () => ({ useHasWorkflow: () => hasWorkflow }));
vi.mock('~/services/api', () => ({ isEscalationActivated: vi.fn() }));

const wrapper = ({ children }: { children: ReactNode }) => (
  <QueryClientProvider client={new QueryClient()}>
    {children}
  </QueryClientProvider>
);

describe('useCanEscalate', () => {
  beforeEach(() => {
    hasWorkflow = true;
    vi.mocked(isEscalationActivated).mockReset();
  });

  it('masque la transmission si l’établissement garde ses tickets dans l’ENT', async () => {
    vi.mocked(isEscalationActivated).mockResolvedValue(false);
    const { result } = renderHook(() => useCanEscalate('college'), { wrapper });
    await waitFor(() => expect(result.current).toBe(false));
    expect(isEscalationActivated).toHaveBeenCalledWith('college');
  });

  it('la garde si l’établissement a un outil', async () => {
    vi.mocked(isEscalationActivated).mockResolvedValue(true);
    const { result } = renderHook(() => useCanEscalate('lycee'), { wrapper });
    await waitFor(() => expect(isEscalationActivated).toHaveBeenCalled());
    expect(result.current).toBe(true);
  });

  it('la masque si un seul établissement de la sélection garde ses tickets', async () => {
    vi.mocked(isEscalationActivated).mockImplementation(
      async (id) => id !== 'college',
    );
    const { result } = renderHook(
      () => useCanEscalate(['lycee', 'college', 'lycee']),
      { wrapper },
    );
    await waitFor(() => expect(result.current).toBe(false));
    expect(isEscalationActivated).toHaveBeenCalledTimes(2);
  });

  it('n’interroge pas le serveur sans le droit ni sans établissement', () => {
    expect(renderHook(() => useCanEscalate(), { wrapper }).result.current).toBe(
      true,
    );
    hasWorkflow = false;
    expect(
      renderHook(() => useCanEscalate('lycee'), { wrapper }).result.current,
    ).toBe(false);
    expect(isEscalationActivated).not.toHaveBeenCalled();
  });
});
