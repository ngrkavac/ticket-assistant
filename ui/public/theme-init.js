// Applies a saved theme before the first paint (see ThemeToggle.tsx). An external file, not an
// inline script, so the Content-Security-Policy can stay at script-src 'self'.
try {
  var t = localStorage.getItem('resolva-theme');
  if (t === 'light' || t === 'dark') document.documentElement.dataset.theme = t;
} catch (e) {}
