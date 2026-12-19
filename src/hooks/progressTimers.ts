// A transfer can restart while its previous result is still on screen.
export function createProgressTimers() {
  const pending = new Map<string, ReturnType<typeof setTimeout>>();

  function cancel(id: string) {
    const timer = pending.get(id);
    if (timer !== undefined) clearTimeout(timer);
    pending.delete(id);
  }

  function schedule(id: string, delay: number, remove: () => void) {
    cancel(id);
    pending.set(id, setTimeout(() => {
      pending.delete(id);
      remove();
    }, delay));
  }

  function clear() {
    pending.forEach((timer) => clearTimeout(timer));
    pending.clear();
  }

  return { cancel, schedule, clear };
}
