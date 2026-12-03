import { renderToStaticMarkup } from 'react-dom/server';
import { describe, expect, it } from 'vitest';
import { App } from './App';

describe('App scaffold', () => {
  it('renders the project heading', () => {
    const html = renderToStaticMarkup(<App />);
    expect(html).toContain('<h1>System Crunch</h1>');
  });

  it('does not render any world data yet', () => {
    const html = renderToStaticMarkup(<App />);
    expect(html).not.toMatch(/<table|<ul|<form/);
  });
});
