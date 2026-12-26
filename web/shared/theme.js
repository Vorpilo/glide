// Runs before the page is drawn, so it never flashes in the wrong colours.
{
  const root = document.documentElement;
  const system = matchMedia('(prefers-color-scheme: dark)');

  const apply = () => {
    const choice = localStorage.getItem('glide.theme') ?? 'system';
    const dark = choice === 'dark' || (choice === 'system' && system.matches);
    root.dataset.theme = dark ? 'dark' : 'light';
  };

  system.addEventListener('change', apply);
  apply();

  addEventListener('DOMContentLoaded', () => {
    const picker = document.querySelector('#theme');
    picker.value = localStorage.getItem('glide.theme') ?? 'system';
    picker.addEventListener('change', () => {
      localStorage.setItem('glide.theme', picker.value);
      apply();
    });
  });
}
