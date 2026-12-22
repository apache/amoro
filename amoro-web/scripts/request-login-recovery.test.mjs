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
import vm from 'node:vm'
import axios from 'axios'
import ts from 'typescript'

const source = readFileSync(new URL('../src/utils/request.ts', import.meta.url), 'utf8')
const { outputText } = ts.transpileModule(source.replaceAll('import.meta.env', '{ PROD: true }'), {
  compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 },
})

async function check(name, run) {
  await run()
  console.log(`Passed: ${name}`)
}

function createClient(path = '/catalogs') {
  const errors = []
  const redirects = []
  const updates = []
  const module = { exports: {} }
  const store = {
    userInfo: { userName: 'admin', roles: ['admin'], privileges: ['Catalogs:view'] },
    updateUserInfo(info) {
      this.userInfo = JSON.parse(JSON.stringify(info))
      updates.push(this.userInfo)
    },
  }
  let instance
  vm.runInNewContext(outputText, {
    module,
    exports: module.exports,
    require: (id) => {
      if (id === 'axios') {
        return { default: {
          ...axios,
          create(config) {
            instance = axios.create(config)
            return instance
          },
        } }
      }
      if (id === 'ant-design-vue')
        return { message: { error: error => errors.push(error) } }
      if (id === '@/store')
        return { default: () => store }
      if (id === '@/router') {
        return { default: {
          currentRoute: { value: { path } },
          push: async (route) => { redirects.push(route.path) },
        } }
      }
      throw new Error(`Unexpected import: ${id}`)
    },
  })
  return {
    ...module.exports,
    errors,
    redirects,
    updates,
    store,
    respond(status, data) {
      let error
      // Axios adapters reject HTTP failures before response fulfillment handlers run.
      instance.defaults.adapter = async (config) => {
        const response = { status, statusText: '', data, headers: {}, config }
        if (status >= 400) {
          error = new axios.AxiosError(`Request failed with status code ${status}`, undefined, config, undefined, response)
          throw error
        }
        return response
      }
      return () => error
    },
    fail(error) {
      instance.defaults.adapter = async () => {
        throw error
      }
    },
  }
}

for (const status of [200, 403]) {
  await check(`login-required response with HTTP ${status} clears the session and redirects`, async () => {
    const client = createClient()
    client.respond(status, { code: 403, message: 'Please login first' })
    assert.equal(await client.default.get('/api/ams/v1/catalogs'), undefined)
    assert.deepEqual(client.store.userInfo, { userName: '', roles: [], privileges: [] })
    assert.equal(client.updates.length, 1)
    assert.deepEqual(client.redirects, ['/login'])
    assert.deepEqual(client.errors, ['Please login first'])
    assert.equal(client.pendingRequest.length, 0)
  })

  await check(`HTTP ${status} recovery respects handleError and the current login route`, async () => {
    for (const [path, options] of [['/catalogs', { handleError: false }], ['/login', {}]]) {
      const client = createClient(path)
      client.respond(status, { code: 403, message: 'Please LOGIN first' })
      await client.default.get('/api/ams/v1/catalogs', options)
      assert.equal(client.store.userInfo.userName, '')
      assert.deepEqual(client.redirects, ['/login'])
      assert.deepEqual(client.errors, [])
    }
  })

  await check(`HTTP ${status} login notifications are deduplicated and can be reset`, async () => {
    const client = createClient()
    client.respond(status, { code: 403, message: 'Please login first' })
    await Promise.all([
      client.default.get('/api/ams/v1/catalogs'),
      client.default.get('/api/ams/v1/settings'),
    ])
    assert.equal(client.updates.length, 2)
    assert.equal(client.redirects.length, 2)
    assert.deepEqual(client.errors, ['Please login first'])
    client.resetLoginTip()
    await client.default.get('/api/ams/v1/catalogs')
    assert.deepEqual(client.errors, ['Please login first', 'Please login first'])
  })
}

await check('HTTP 403 recovery also applies when returnCode is requested', async () => {
  const client = createClient()
  client.respond(403, { code: 403, message: 'Please login first' })
  await client.default.get('/api/ams/v1/catalogs', { returnCode: true })
  assert.equal(client.store.userInfo.userName, '')
  assert.deepEqual(client.redirects, ['/login'])
})

await check('other HTTP failures preserve the session and reject the original error', async () => {
  for (const [status, data] of [
    [403, { code: 403, message: 'No permission' }],
    [403, {}],
    [403, null],
    [403, { message: { detail: 'Forbidden' } }],
    [500, { code: 403, message: 'Please login first' }],
  ]) {
    const client = createClient()
    const getError = client.respond(status, data)
    await assert.rejects(client.default.get('/api/ams/v1/catalogs'), error => error === getError())
    assert.equal(client.store.userInfo.userName, 'admin')
    assert.deepEqual(client.updates, [])
    assert.deepEqual(client.redirects, [])
    assert.deepEqual(client.errors, [`Request failed with status code ${status}`])
    assert.equal(client.pendingRequest.length, 0)
  }
})

await check('business permission failures retain their message without session recovery', async () => {
  const client = createClient()
  client.respond(200, { code: 403, message: 'No permission' })
  await assert.rejects(client.default.get('/api/ams/v1/catalogs'), { message: 'No permission' })
  assert.equal(client.store.userInfo.userName, 'admin')
  assert.deepEqual(client.redirects, [])
  assert.deepEqual(client.errors, ['No permission'])
})

await check('HTTP permission failures respect handleError and still reject with returnCode', async () => {
  const client = createClient()
  const getError = client.respond(403, { code: 403, message: 'No permission' })
  await assert.rejects(
    client.default.get('/api/ams/v1/catalogs', { handleError: false, returnCode: true }),
    error => error === getError(),
  )
  assert.equal(client.store.userInfo.userName, 'admin')
  assert.deepEqual(client.updates, [])
  assert.deepEqual(client.redirects, [])
  assert.deepEqual(client.errors, [])
  assert.equal(client.pendingRequest.length, 0)
})

await check('network failures respect handleError and retain the original rejection', async () => {
  for (const handleError of [true, false]) {
    const client = createClient()
    const error = new Error('Network Error')
    client.fail(error)
    await assert.rejects(client.default.get('/api/ams/v1/catalogs', { handleError }), actual => actual === error)
    assert.equal(client.store.userInfo.userName, 'admin')
    assert.deepEqual(client.updates, [])
    assert.deepEqual(client.redirects, [])
    assert.deepEqual(client.errors, handleError ? ['Network Error'] : [])
  }
})

await check('successful results and fulfilled returnCode responses remain compatible', async () => {
  const client = createClient()
  for (const code of [0, 200]) {
    client.respond(200, { code, result: ['catalog'] })
    assert.deepEqual(await client.default.get('/api/ams/v1/catalogs'), ['catalog'])
  }
  const data = { code: 403, message: 'Please login first' }
  client.respond(200, data)
  assert.deepEqual(await client.default.get('/api/ams/v1/catalogs', { returnCode: true }), data)
  assert.equal(client.store.userInfo.userName, 'admin')
  assert.deepEqual(client.redirects, [])
  assert.deepEqual(client.errors, [])
})
