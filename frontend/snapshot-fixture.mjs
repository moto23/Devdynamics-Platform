// Isolated test data only. Never publish this fixture.
export function fixture(now = Date.now(), first = 6) {
  const date = new Date(now).toISOString().slice(0, 10);
  return { schemaVersion: 1, id: '11111111-1111-4111-8111-111111111111', source: 'GitHub',
    generatedAt: new Date(now - 1000).toISOString(), expiresAt: new Date(now + 120_000).toISOString(),
    coverageStart: date, repositories: [{ fullName: 'fixture/repo', url: 'https://github.com/fixture/repo',
      lastSuccessfulSyncAt: new Date(now - 2000).toISOString(),
      totals: { commits: first, pullRequests: 3, openPullRequests: 1, contributors: 2, commitContributors: 1,
        pullContributors: 2, mergedPullRequests: 1, firstCommit: null, lastCommit: null, firstPull: null, lastPull: null,
        averageCycleHours: 3, medianCycleHours: 3, p95CycleHours: 3 },
      days: [{ date, commits: first, opened: 3, merged: 1 }] }] };
}
