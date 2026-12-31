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

const assert = require('node:assert/strict')
const { readFileSync } = require('node:fs')
const { join } = require('node:path')
const { test } = require('node:test')
const { compileFunction } = require('node:vm')
const vue = require('vue')
const { compileScript, parse } = require('vue/compiler-sfc')
const ts = require('typescript')

// Mount the actual Cleanup component without a browser or the Ant Design layout.
function loadComponent(name, imports) {
  const filename = join(__dirname, '../src/views/tables/components', name)
  const { descriptor } = parse(readFileSync(filename, 'utf8'), { filename })
  const { content } = compileScript(descriptor, { id: name, inlineTemplate: true })
  const { outputText } = ts.transpileModule(content, {
    compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 },
  })
  const exports = {}
  const load = compileFunction(outputText, ['require', 'exports'], { filename })
  load((id) => {
    assert.ok(Object.hasOwn(imports, id), `Missing test dependency ${id}`)
    return imports[id]
  }, exports)
  return exports.default
}

function element(tag) {
  return { tag, text: '', props: {}, children: [] }
}

function remove(node) {
  const siblings = node.parent?.children
  if (siblings)
    siblings.splice(siblings.indexOf(node), 1)
  node.parent = null
}

const renderer = vue.createRenderer({
  createElement: element,
  createComment: () => element('#comment'),
  createText: text => ({ ...element('#text'), text }),
  setText: (node, text) => { node.text = text },
  setElementText(node, text) {
    node.text = text
    node.children = []
  },
  patchProp: (node, key, prev, value) => { node.props[key] = value },
  parentNode: node => node.parent,
  nextSibling: node => node.parent?.children[node.parent.children.indexOf(node) + 1],
  remove,
  insert(node, parent, anchor) {
    remove(node)
    const index = anchor ? parent.children.indexOf(anchor) : parent.children.length
    parent.children.splice(index, 0, node)
    node.parent = parent
  },
})

function descendants(node) {
  return [node, ...node.children.flatMap(descendants)]
}

test('Cleanup shows summaries without task actions and keeps existing task links', async () => {
  // Descriptors can report the same action name with or without task details.
  const process = { optimizingType: 'EXPIRE-SNAPSHOTS', status: 'RUNNING' }
  const list = [
    { ...process, processId: '98765432101234567', summaryOnly: true },
    { ...process, processId: '42', status: 'SUCCESS', summaryOnly: true, summary: { outcome: 'executed' } },
    { ...process, processId: '12345' },
  ]
  const rows = Promise.withResolvers()
  const details = []
  const t = key => key
  const imports = {
    vue,
    'vue-i18n': { useI18n: () => ({ t }) },
    'vue-router': { useRoute: () => ({ query: { catalog: 'c', db: 'db', table: 't' } }) },
    'ant-design-vue': {},
    '@/hooks/usePagination': { usePagination: () => ({ current: 1, pageSize: 25 }) },
    '@/utils/permission': { canManageTable: () => true },
    '@/utils/index': { bytesToSize: String },
    '@/services/table.service': {
      getTableProcessTypes: async () => ({}),
      getOptimizingProcesses: () => rows.promise,
      getTasksByOptimizingProcessId: async ({ processId }) => {
        details.push(processId)
        return { list: [], total: 0 }
      },
    },
  }
  imports['./Optimizing.vue'] = { default: loadComponent('Optimizing.vue', imports) }
  const app = renderer.createApp(loadComponent('Cleanup.vue', imports))
  app.config.globalProperties.$t = t
  for (const name of ['ASpace', 'ASelect', 'AButton', 'ARow', 'ACol', 'ATooltip', 'ABreadcrumb', 'ABreadcrumbItem', 'QuestionCircleOutlined']) {
    app.component(name, (props, { slots }) => vue.h(name, props, slots.default?.()))
  }
  app.component('ATable', (props, { slots }) => vue.h('table', (props['data-source'] || []).map(record => vue.h('tr', { id: record.processId }, [
    slots.bodyCell({ column: { dataIndex: 'processId' }, record }),
    slots.expandedRowRender?.({ record }),
  ]))))
  const root = element('root')
  const buttons = () => descendants(root).filter(node => node.tag === 'AButton')
  const text = node => descendants(node).map(child => child.text).join('').trim()
  try {
    app.mount(root)
    rows.resolve({ list, total: list.length })
    await rows.promise
    await vue.nextTick()
    const [running, finished] = descendants(root).filter(node => node.tag === 'tr')
    assert.equal(text(running), list[0].processId)
    assert.match(text(finished), /42.*outcome.*executed/)
    assert.deepEqual(buttons().map(text), [list[2].processId])
    buttons()[0].props.onClick()
    await vue.nextTick()
    assert.deepEqual(details, [list[2].processId])
    assert.deepEqual(buttons().map(text), ['cancelProcess'])
  }
  finally {
    app.unmount()
  }
})
