/*
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import vm from 'node:vm'
import ts from 'typescript'
import * as Vue from 'vue'

const require = createRequire(import.meta.url)
const requireVueDependency = createRequire(require.resolve('vue/package.json'))
const { parse, compileScript } = requireVueDependency('@vue/compiler-sfc')
const source = readFileSync(new URL('../src/views/catalogs/TableFilterSelector.vue', import.meta.url), 'utf8')
const { descriptor } = parse(source)
const script = compileScript(descriptor, { id: 'table-filter-selector-test' })
const { outputText } = ts.transpileModule(script.content, {
  compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 },
})

const groups = {
  iceberg_db: ['opt_minor_verify', 'opt_minor_verify_01', 'opt_minor_verify_02'],
  test_db: ['opt_minor_verify_01', 'opt_minor_verify_02'],
}
const allTables = Object.entries(groups).flatMap(([db, names]) => names.map(name => `${db}.${name}`))

function createSelector(value, matched = [], fail = false, overrides = {}) {
  const events = []
  const errors = []
  const calls = []
  const module = { exports: {} }
  const services = {
    getTableFilterDatabaseList: async () => {
      if (fail)
        throw new Error('catalog unavailable')
      return Object.keys(groups)
    },
    getTableFilterTableList: async ({ db }) => groups[db].map(name => ({ name, matched: matched.includes(`${db}.${name}`) })),
    ...overrides,
  }
  for (const [name, service] of Object.entries(services)) {
    services[name] = (...args) => {
      calls.push([name, ...args])
      return service(...args)
    }
  }
  vm.runInNewContext(outputText, {
    module,
    exports: module.exports,
    require: (id) => {
      if (id === 'vue')
        return Vue
      if (id === 'vue-i18n')
        return { useI18n: () => ({ t: key => key }) }
      if (id === 'ant-design-vue')
        return { message: { error: error => errors.push(error) } }
      if (id === '@/services/table.service')
        return services
      throw new Error(`Unexpected import: ${id}`)
    },
  })
  const props = Vue.reactive({ catalogName: 'test_catalog', modelValue: value, disabled: false })
  const state = module.exports.default.setup(props, {
    expose() {},
    emit: (name, payload) => events.push([name, payload]),
  })
  return { state, props, events, errors, calls }
}

function deferred() {
  let resolve
  let reject
  const promise = new Promise((resolvePromise, rejectPromise) => {
    resolve = resolvePromise
    reject = rejectPromise
  })
  return { promise, resolve, reject }
}

// This assertion also fails against the old eager-loading implementation.
{
  const { state, calls } = createSelector('iceberg_db\\.opt_minor_verify', ['iceberg_db.opt_minor_verify'])
  await state.openSelector()
  assert.deepEqual(calls.map(([name, params]) => [name, params?.db]), [
    ['getTableFilterDatabaseList', undefined],
    ['getTableFilterTableList', 'iceberg_db'],
  ], 'opening must load only the initial database, not every database or catalog-wide matches')
  state.toggleTable('iceberg_db.opt_minor_verify', false)
  state.toggleTable('iceberg_db.opt_minor_verify_01', true)
  await state.selectDatabase('test_db')
  await state.selectDatabase('iceberg_db')
  assert.equal(calls.length, 3, 'returning to a loaded database must reuse its cached table list')
  assert.ok(state.selectedKeys.value.has('iceberg_db.opt_minor_verify_01'))
  assert.equal(state.selectedKeys.value.has('iceberg_db.opt_minor_verify'), false, 'cached saved matches must not reselect a deselected exact rule')
}

{
  const { state, events } = createSelector('')
  await state.openSelector()
  state.toggleTable('iceberg_db.opt_minor_verify_01', true)
  await state.selectDatabase('test_db')
  state.toggleTable('test_db.opt_minor_verify_02', true)
  assert.equal(state.selectedKeys.value.size, 2, 'switching databases must preserve pending selections')
  assert.equal(events.length, 0, 'selecting tables must not persist before confirmation')
  state.confirmSelection()
  assert.equal(events[0][1], 'iceberg_db\\.opt_minor_verify_01|test_db\\.opt_minor_verify_02')
}

{
  const original = '(iceberg_db\\.opt_minor_verify)|(test_db\\.opt_minor_verify_01)|(iceberg_db\\.opt_minor_verify_02)'
  const { state, events } = createSelector(original, [
    'iceberg_db.opt_minor_verify',
    'test_db.opt_minor_verify_01',
    'iceberg_db.opt_minor_verify_02',
  ])
  await state.openSelector()
  assert.equal(state.selectedKeys.value.size, 3, 'legacy grouped exact rules must be recognized')
  assert.equal(state.inheritedKeys.value.size, 0, 'exact rules remain editable')
  state.toggleTable('iceberg_db.opt_minor_verify_02', false)
  state.toggleTable('iceberg_db.opt_minor_verify_01', true)
  state.confirmSelection()
  assert.equal(events[0][1], 'iceberg_db\\.opt_minor_verify|iceberg_db\\.opt_minor_verify_01|test_db\\.opt_minor_verify_01')
}

{
  const original = 'iceberg_db\\.opt_minor_verify_.*|test_db\\.opt_minor_verify_0[12]'
  const matched = allTables.filter(name => !name.endsWith('.opt_minor_verify'))
  const { state, events } = createSelector(original, matched)
  await state.openSelector()
  assert.equal(state.inheritedKeys.value.size, 2, 'only the opened database is matched initially')
  await state.selectDatabase('test_db')
  assert.equal(state.inheritedKeys.value.size, 4, 'all custom-regex matches must be locked')
  assert.equal(state.selectedCount.value, 0, 'the badge counts exact selections, not lazily discovered regex matches')
  state.toggleTable('iceberg_db.opt_minor_verify_01', false)
  assert.ok(state.selectedKeys.value.has('iceberg_db.opt_minor_verify_01'))
  state.toggleTable('iceberg_db.opt_minor_verify', true)
  state.confirmSelection()
  assert.equal(events[0][1], `${original}|iceberg_db\\.opt_minor_verify`)
}

{
  const { state, props, events } = createSelector('iceberg_db\\.opt_minor_verify')
  await state.openSelector()
  state.toggleTable('test_db.opt_minor_verify_02', true)
  state.visible.value = false
  assert.equal(props.modelValue, 'iceberg_db\\.opt_minor_verify', 'cancel must leave the text unchanged')
  assert.equal(events.length, 0)
  await state.openSelector()
  assert.equal(state.selectedKeys.value.size, 1, 'reopening must discard cancelled selections')
}

{
  const { state } = createSelector('')
  await state.openSelector()
  await state.selectDatabase('iceberg_db')
  state.tableSearch.value = '_01'
  state.toggleVisibleTables(true)
  assert.deepEqual([...state.selectedKeys.value], ['iceberg_db.opt_minor_verify_01'])
  await state.selectDatabase('test_db')
  state.tableSearch.value = '_02'
  state.toggleVisibleTables(true)
  state.toggleVisibleTables(false)
  assert.deepEqual([...state.selectedKeys.value], ['iceberg_db.opt_minor_verify_01'], 'batch changes must not affect another database')
  state.databaseSearch.value = 'TEST'
  assert.deepEqual([...state.filteredDatabases.value], ['test_db'], 'database search is case insensitive')
}

{
  const { state, events } = createSelector('(iceberg_db\\.opt_minor_verify)|(iceberg_db\\.opt_minor_verify)')
  await state.openSelector()
  state.toggleTable('iceberg_db.opt_minor_verify', true)
  state.confirmSelection()
  assert.equal(events[0][1], 'iceberg_db\\.opt_minor_verify', 'exact rules must be deduplicated without nested groups')
  const special = 'a$b.t.[x]+'
  assert.equal(state.getExactTableKey(state.escapeRegex(special)), special, 'regex metacharacters must round trip')
}

{
  const { state } = createSelector('(?i)iceberg_db\\.OPT_MINOR_VERIFY_.*|(?:test_db\\.opt_minor_verify_01)')
  assert.equal(state.customPatterns.value.length, 2, 'Java regex groups must not be stripped')
}

{
  const { state, errors, events } = createSelector('iceberg_db\\.opt_minor_verify', [], true)
  await state.openSelector()
  assert.equal(errors.length, 1)
  assert.equal(state.loading.value, false)
  assert.equal(events.length, 0, 'loading failures must not emit changes')
}

{
  const names = Array.from({ length: 1000 }, (_, index) => `db_${String(index).padStart(4, '0')}`)
  const { state, calls } = createSelector('db_0999\\.saved', [], false, {
    getTableFilterDatabaseList: async () => names,
    getTableFilterTableList: async ({ db }) => {
      assert.equal(db, 'db_0999', 'unvisited databases must not be queried')
      return [{ name: 'saved', matched: true }]
    },
  })
  await state.openSelector()
  assert.equal(calls.length, 2, 'request count on open must not grow with database count')
  assert.equal(state.activeDatabase.value, 'db_0999', 'prefer a database with an existing exact selection')
  assert.equal(state.inheritedKeys.value.size, 0, 'saved exact rules remain editable')
}

{
  const first = deferred()
  const second = deferred()
  const started = deferred()
  const { state, calls, events } = createSelector('', [], false, {
    getTableFilterTableList: ({ db }) => {
      started.resolve()
      return db === 'iceberg_db' ? first.promise : second.promise
    },
  })
  const opening = state.openSelector()
  await started.promise
  assert.equal(state.tableLoading.value, true)
  const switchDatabase = state.selectDatabase('test_db')
  const returnToFirst = state.selectDatabase('iceberg_db')
  const returnToSecond = state.selectDatabase('test_db')
  assert.equal(calls.filter(([name]) => name === 'getTableFilterTableList').length, 2, 'in-flight requests must also be reused')
  first.resolve([{ name: 'first', matched: false }])
  await opening
  await returnToFirst
  assert.equal(state.activeDatabase.value, 'test_db')
  assert.equal(state.tableLoading.value, true, 'a slower active database must keep its own loading state')
  state.confirmSelection()
  assert.equal(events.length, 0, 'confirmation is blocked while the active database is loading')
  second.resolve([{ name: 'second', matched: true }])
  await switchDatabase
  await returnToSecond
  assert.equal(state.tableLoading.value, false)
  assert.deepEqual(state.activeDatabaseTables.value.map(table => table.key), ['test_db.second'])
  assert.ok(state.inheritedKeys.value.has('test_db.second'))
}

{
  let attempts = 0
  const { state, errors, events } = createSelector('iceberg_db\\.opt_minor_verify', [], false, {
    getTableFilterTableList: async ({ db }) => {
      if (db === 'test_db' && ++attempts === 1)
        throw new Error('database timeout')
      return groups[db].map(name => ({ name, matched: false }))
    },
  })
  await state.openSelector()
  state.toggleTable('iceberg_db.opt_minor_verify_01', true)
  await state.selectDatabase('test_db')
  assert.equal(errors.length, 1)
  assert.equal(state.tableLoading.value, false)
  assert.equal(state.tablesByDatabase.value.has('test_db'), false, 'failed loads must not poison the cache')
  await state.selectDatabase('test_db')
  state.toggleTable('test_db.opt_minor_verify_02', true)
  await state.selectDatabase('iceberg_db')
  state.confirmSelection()
  assert.equal(events[0][1], 'iceberg_db\\.opt_minor_verify|iceberg_db\\.opt_minor_verify_01|test_db\\.opt_minor_verify_02')
}

{
  const stale = deferred()
  const started = deferred()
  let attempts = 0
  const { state, errors, events } = createSelector('iceberg_db\\.opt_minor_verify', [], false, {
    getTableFilterTableList: async () => {
      started.resolve()
      return ++attempts === 1 ? stale.promise : [{ name: 'fresh', matched: false }]
    },
  })
  const opening = state.openSelector()
  await started.promise
  state.visible.value = false
  await state.openSelector()
  stale.resolve([{ name: 'cancelled', matched: true }])
  await opening
  assert.deepEqual(state.activeDatabaseTables.value.map(table => table.tableName), ['fresh'], 'old modal responses must not overwrite a reopened modal')
  assert.equal(state.inheritedKeys.value.size, 0)
  assert.equal(errors.length, 0)
  assert.equal(events.length, 0)
}

{
  const { state, calls } = createSelector('', [], false, {
    getTableFilterDatabaseList: async () => ['empty'],
    getTableFilterTableList: async () => [],
  })
  await state.openSelector()
  await state.selectDatabase('empty')
  assert.equal(calls.length, 2, 'empty databases must be cached too')
  assert.equal(state.activeDatabaseTables.value.length, 0)
  state.visible.value = false
  await state.openSelector()
  assert.equal(calls.length, 4, 'a new modal session must refresh the database cache')
  const empty = createSelector('', [], false, { getTableFilterDatabaseList: async () => [] })
  await empty.state.openSelector()
  assert.equal(empty.calls.length, 1, 'an empty catalog must not issue a table request')
}

console.log('Table filter selector: 14 scenarios passed')
