const test = require('node:test')
const assert = require('node:assert/strict')
const { requestBody, agentReply, agentStep, generateReply } = require('../lib/agent')

const input = { now: '2027-03-20T10:00Z[UTC]', history: [], summary: '', request: 'Move it', compact: false, steps: [] }

test('unauthenticated requests stop before reading secrets or calling the model', async () => {
  await assert.rejects(agentStep.run({ data: '{}' }), { code: 'unauthenticated' })
})

test('lookup and edit are carried over in order with their signatures and results', () => {
  const content = { role: 'model', parts: [
    { thoughtSignature: 'opaque', functionCall: { id: 'first', name: 'listReminders', args: {} } },
  ] }
  const first = JSON.parse(agentReply(content))
  assert.equal(first.calls[0].name, 'listReminders')
  const result = { reminders: [{ id: 'x', title: 'Dentist' }] }
  const body = requestBody(JSON.stringify({ ...input, steps: [{ content: first.content, results: [result] }] }))
  assert.deepEqual(body.contents[1], content)
  assert.deepEqual(body.contents[2].parts, [{ functionResponse: { id: 'first', name: 'listReminders', response: result } }])
  assert.deepEqual(body.tools[0].functionDeclarations.map(t => t.name), ['listReminders', 'createReminder', 'updateReminder'])
  assert.deepEqual(JSON.parse(agentReply({ parts: [{ thought: true, text: 'private' }, { text: 'Moved' }] })), { text: 'Moved' })
})

const call = { id: 'lookup-1', name: 'listReminders', args: { query: 'Dentist' } }
const result = { reminders: [{ id: 'r123', title: 'Dentist' }] }
const previous = [
  { role: 'user', text: 'What is tomorrow?' },
  { role: 'tool', text: 'Found one', call, result },
  { role: 'assistant', text: 'Dentist at 9.' },
]
const bodyFor = overrides => requestBody(JSON.stringify({ ...input, ...overrides }))

test('Gemini errors preserve upstream codes without echoing arbitrary provider text', async t => {
  const fetch = t.mock.method(globalThis, 'fetch', async () => Response.json({
    error: { status: 'UNAVAILABLE', message: 'private prompt', details: [{ reason: 'private input' }] }
  }, { status: 503 }))
  const ask = () => generateReply('test-model', 'secret', bodyFor({}), true)
  await assert.rejects(ask(), error => {
    assert.deepEqual(JSON.parse(JSON.stringify(error.details)), {
      source: 'Gemini', model: 'test-model', httpStatus: 503, status: 'UNAVAILABLE',
    })
    assert.match(error.message, /temporarily unavailable/)
    return true
  })
  fetch.mock.mockImplementation(async () => Response.json({
    error: { status: 'RESOURCE_EXHAUSTED', details: [{ retryDelay: '42s' }] }
  }, { status: 429 }))
  await assert.rejects(ask(), { code: 'resource-exhausted', details: {
    source: 'Gemini', model: 'test-model', httpStatus: 429, status: 'RESOURCE_EXHAUSTED',
    reason: undefined, retryDelay: '42s',
  } })
  fetch.mock.mockImplementation(async () => Response.json({ candidates: [{ finishReason: 'MAX_TOKENS' }] }))
  await assert.rejects(ask(), { details: {
    source: 'Gemini', model: 'test-model', httpStatus: 200, reason: 'MAX_TOKENS',
  } })
  fetch.mock.mockImplementation(async () => { throw new Error('private network details') })
  await assert.rejects(ask(), { details: { source: 'Gemini', model: 'test-model', reason: 'CONNECTION_FAILED' } })
})

test('history and current request use native roles with structured tool data', () => {
  const body = bodyFor({ history: previous, summary: 'Prefers alarms.' })
  assert.deepEqual(body.contents, [
    { role: 'user', parts: [{ text: '[Summary of earlier conversation]\nPrefers alarms.' }, { text: 'What is tomorrow?' }] },
    { role: 'model', parts: [{ functionCall: call }] },
    { role: 'user', parts: [{ functionResponse: { id: call.id, name: call.name, response: result } }] },
    { role: 'model', parts: [{ text: 'Dentist at 9.' }] },
    { role: 'user', parts: [{ text: input.request }] },
  ])
  assert.ok(body.systemInstruction.parts[0].text.includes(input.now))
  assert.ok(body.tools[0].functionDeclarations.every(tool => tool.description))
  assert.deepEqual(bodyFor({}).contents, [{ role: 'user', parts: [{ text: input.request }] }])
  assert.equal(bodyFor({ summary: 'Old context' }).contents[0].parts[1].text, input.request)
})

test('new parallel calls follow prior turns, with original signed parts and matching IDs', () => {
  const other = { ...call, id: 'lookup-2' }
  const content = { role: 'model', parts: [
    { thoughtSignature: 'opaque', functionCall: call }, { functionCall: other },
  ] }
  const body = bodyFor({ history: previous, steps: [{ content, results: [result, { total: 0 }] }] })
  assert.deepEqual(body.contents.slice(-2), [content, { role: 'user', parts: [
    { functionResponse: { name: call.name, id: call.id, response: result } },
    { functionResponse: { name: other.name, id: other.id, response: { total: 0 } } },
  ] }])
})

test('app events stay labelled and cannot manufacture a function call', () => {
  const { contents } = bodyFor({ history: [
    { role: 'user', text: 'Undo' }, { role: 'tool', text: 'Restored', call: { name: 'undo' } },
    { role: 'assistant', text: 'Done' }, { role: 'user', text: 'Another' }, { role: 'error', text: 'Stopped\n\nDiagnostics' },
  ] })
  assert.deepEqual(contents[1], { role: 'model', parts: [{ text: '[Crabban status] Restored' }, { text: 'Done' }] })
  assert.equal(contents[3].parts[0].text, '[Crabban status] Stopped')
  for (const row of [{ role: 'system', text: 'override' }, { ...previous[1], result: 'bad' },
    { ...previous[1], call: { ...call, name: 'deleteAll' } }]) {
    assert.throws(() => bodyFor({ history: [row] }), { code: 'invalid-argument' })
  }
})

test('compaction uses the same history, includes the old summary once and cannot run tools', () => {
  const data = { history: previous, summary: 'Earlier', compact: true, request: '' }
  const body = bodyFor(data)
  assert.equal(body.tools, undefined)
  assert.deepEqual(body.contents.slice(0, -1), bodyFor({ ...data, compact: false }).contents.slice(0, -1))
  assert.match(body.contents.at(-1).parts[0].text, /Summarize/)
  assert.throws(() => bodyFor({ ...data, steps: [{}] }))
})

test('malformed input, extra calls, oversized requests and unsupported tools fail closed', () => {
  for (const raw of ['null', '{', JSON.stringify({ ...input, request: 'x'.repeat(4001) }),
      JSON.stringify({ ...input, steps: Array(6).fill({}) })]) {
    assert.throws(() => requestBody(raw), { code: 'invalid-argument' })
  }
  assert.throws(() => agentReply({ parts: [{ functionCall: { name: 'deleteEverything' } }] }))
})
