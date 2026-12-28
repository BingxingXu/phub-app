import {readFileSync} from 'node:fs'
import {createHash} from 'node:crypto'
import {strict as assert} from 'node:assert'
const root = new URL('../../../../../tools/distribution/',import.meta.url)
for (const record of JSON.parse(readFileSync(new URL('services.json', root)))) {
  const dir = new URL('services/'+record.slug+'/',root)
  for (const [path, expected] of [['api.json',record.apiSha256],['service.js',record.bundle]])
    assert.equal(createHash('sha256').update(readFileSync(new URL(path,dir))).digest('hex'),expected)
  const {createService} = await import(new URL('service.js',dir))
  const methods = createService({emit(){}}).methods
  const read = () => methods[record.readMethod]()
  const write = (n,expectedRevision) => methods[record.writeMethod]({[record.valueKey]:n, expectedRevision})
  assert.equal(read()[record.valueKey],record.minimum)
  assert.equal(write(record.minimum + record.step,0).revision,1)
  assert.throws(()=>write(record.minimum,0))
  assert.throws(()=>write(record.maximum+1,1))
  assert.equal(write(record.minimum,1).revision,2)
  methods.stop()
  assert.equal(read().ready,false)
  assert.throws(()=>write(record.minimum + record.step,3))
}
