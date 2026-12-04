// Apply the shared theme before Angular paints a directly opened route.
let preference;
try { preference = localStorage.getItem('dd-appearance'); } catch { /* Storage can be disabled. */ }
document.documentElement.dataset.theme = preference === 'dark' || preference === 'light'
  ? preference : matchMedia('(prefers-color-scheme: light)').matches ? 'light' : 'dark';

// Start the first-visit illustration while the application modules download.
if (location.pathname === '/' && !location.search) {
  const link = document.createElement('link');
  link.rel = 'preload';
  link.as = 'image';
  link.fetchPriority = 'high';
  link.href = '/media/flow-study.svg';
  document.head.append(link);
}
