import {test, expect} from 'bun:test';
import {parseAgentContext} from '../src/agent-context';
import * as sdk from '../src/advice';

test('read-only suggestions survive the v1 scalar context and reject ambiguous choices',()=>{
  const fields=sdk.adviceFields('en', 'Look left', 'Look right');
  expect(parseAgentContext({...fields, score:3})).toEqual({
    phubAdviceV1:'en',phubTip1:'Look left',phubTip2:'Look right',score:3
  });
  for(const unusable of ['', '  ', 'a\nb', 'a\u2028b','a\u202eb', 'x'.repeat(81), 'Look left'])
    expect(sdk.adviceFields('en','Look left',unusable)).toEqual({});
});
