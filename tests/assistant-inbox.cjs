const { readFileSync } = require('node:fs');
const assert = require('node:assert/strict');
const { test } = require('node:test');

// Host-side wiring checks; geometry and accessibility traversal require Android.
const activity = readFileSync(`${__dirname}/../app/src/main/java/app/fastnotes/MainActivity.java`, 'utf8');
function body(name) {
  const start = activity.search(new RegExp(`^  private [^\\n]+ ${name}\\(`, 'm'));
  if (start < 0) return '';
  return activity.slice(start, activity.indexOf('\n  }', start));
}

test('review status and cost appear above secondary controls', () => {
  const page = body('managerPage');
  const review = body('managerReviewPanel');
  assert.match(page, /managerReviewPanel\(\)/);
  assert.match(review, /analysisStatusText\(\)[\s\S]*Проверить заметки[\s\S]*Без дневного лимита\. Запросы платные[\s\S]*История проверок[\s\S]*limitButton\(/);
  assert.match(review, /this::manualAnalysis/);
});

test('inbox uses compact rows and retains plan, question and preview paths', () => {
  assert.match(body('managerPage'), /managerProposalRow\(p, manager\)/);
  const row = body('managerProposalRow');
  assert.match(row, /proposalLabel\(p\)[\s\S]*note\.title/);
  assert.match(row, /clarifyOptions\(/);
  assert.match(row, /planOfferActions\(/);
  assert.match(row, /отдельный платный запрос/);
  assert.match(row, /managerActionPair\([\s\S]*previewProposal\(p\)[\s\S]*"dismissed"/);
  assert.match(row, /openNote\(id\)/);
  assert.match(body('managerActionPair'), /noteAssistantActions\(/);
});

test('plan actions use inbox layout regardless of the previous popup', () => {
  assert.match(body('managerProposalRow'), /planOfferActions\(item, p, manager, this::render, true\)/);
  assert.doesNotMatch(body('planOfferActions'), /suggestionsPopup\s*==\s*null/);
});
