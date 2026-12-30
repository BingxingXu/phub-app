// The host binds each request to the verified owner, app and launch.
// Keep this SDK independent of DOM APIs (Lynx background runtimes).
type Json = Record<string, any>;
export type RigArtifact = {id:string; type:string; bytes:number};
export type RigResult = {text:string; artifacts:RigArtifact[]};
export type RigHandler = (args:Json) => unknown | Promise<unknown>;
export type RigDefinition = {name:string; description:string; inputSchema:Json};
export type RigRequest = {
  skill:string; prompt:string; tools:string[]; conversation?:string; image?:string;
  frames?:{id:string;ms:number}[]; stream?:boolean; mcp?:RigHandler;
  onEvent?:(event:Json)=>void;
};
export type RigTransport = (raw:string, reply:(json:string)=>void)=>void;
const alphabet = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/';
function encode(text:string) {
  const bytes = encodeURIComponent(text).replace(/%([0-9A-F]{2})/g,(_,h)=>String.fromCharCode(parseInt(h,16)));
  let data='';
  for(let i=0;i<bytes.length;i+=3) {
    const n=(bytes.charCodeAt(i)<<16)|(bytes.charCodeAt(i+1)<<8)|bytes.charCodeAt(i+2);
    data+=alphabet[n>>>18]+alphabet[(n>>>12)&63]+(i+1<bytes.length?alphabet[(n>>>6)&63]:'=')+(i+2<bytes.length?alphabet[n&63]:'=');
  }
  return data;
}
function decode(data:string) {
  let bytes='',bits=0,n=0;
  for(const char of data) {
    if(char==='=') break;
    n=(n<<6)|alphabet.indexOf(char);
    bits+=6;
    if(bits>=8) {
      bits-=8;
      bytes+='%'+('0'+((n>>>bits)&255).toString(16)).slice(-2);
    }
  }
  return decodeURIComponent(bytes);
}
function native(raw:string,reply:(json:string)=>void) {
  'background only';
  const host=typeof NativeModules==='undefined'?undefined:NativeModules.MiniAppHost as {rig?:RigTransport};
  if(!host?.rig) throw Error('unavailable');
  host.rig(raw,reply);
}

export function createRig(send:RigTransport=native) {
  'background only';
  let queue=Promise.resolve(),grant:Promise<boolean>|undefined,seq=0;
  const handlers=new Map<string,{definition:RigDefinition;invoke:RigHandler}>();
  function rpc(payload:Json|string):Promise<Json> {
    const raw=typeof payload==='string'?payload:'v3:'+JSON.stringify(payload);
    const next=queue.then(()=>new Promise<Json>((resolve,reject)=>{
      const timer=setTimeout(()=>reject(Error('bridge_timeout')),raw==='authorizeAgent'?120000:15000);
      try {
        send(raw,result=>{
          clearTimeout(timer);
          try {
            const value=JSON.parse(result);
            if(value.ok!==true)throw Error(value.error?.code||value.error||'unavailable');
            resolve(value);
          }catch(e){reject(e)}
        });
      }catch(e){clearTimeout(timer);reject(e)}
    }));
    queue=next.then(()=>{},()=>{});
    return next;
  }
  async function upload(data:string,id?:string,path?:string) {
    const upload='u'+Date.now()+'_'+(++seq);
    try {
      for(let i=0;i<data.length;i+=32768) {
        const end=i+32768>=data.length;
        const r=await rpc({op:'upload',kind:path?'markdown':id?'skill':'image',id,path,upload,offset:i/4*3,data:data.slice(i,i+32768),end});
        if(end)return r.id as string;
      }
      throw Error('empty');
    }catch(e){await rpc({op:'discard',upload}).catch(()=>{});throw e}
  }
  async function download(op:string,id?:string,path?:string) {
    let offset=0,preview:string|undefined;
    const parts:string[]=[];
    for(;;){
      const chunk=await rpc({op,id,path,offset,preview});
      preview=chunk.preview;
      parts.push(chunk.data);
      if(chunk.end)return parts.join('');
      if(chunk.offset<=offset)throw Error('offset');
      offset=chunk.offset;
    }
  }
  return {
    authorize(){
      if(!grant)grant=rpc('authorizeAgent').then(r=>r.granted===true).catch(error=>{
        grant=undefined;
        throw error;
      });
      return grant;
    },
    skills:{
      async install({id,files}:{id:string;files:Record<string,string>}){
        const data=JSON.stringify(files);
        if(data.length<14000)await rpc({op:'install',id,files});
        else await upload(encode(data),id);
      },
      async list():Promise<string[]>{return (await rpc({op:'list'})).skills},
      async read(id:string,path='SKILL.md'){return decode(await download('read',id,path))},
      async write(id:string,path:string,text:string){
        if(JSON.stringify(text).length<14000)await rpc({op:'write',id,path,text});
        else await upload(encode(text),id,path);
      },
      async remove(id:string):Promise<boolean>{return (await rpc({op:'remove',id})).removed},
    },
    assets:{
      upload:(base64:string)=>upload(base64),
      read:(id:string)=>download('asset',id),
      async preview(id?:string){return 'data:image/png;base64,'+await download('preview',id)},
      async remove(id:string):Promise<boolean>{return (await rpc({op:'deleteAsset',id})).removed},
    },
    tools:{
      register(definition:RigDefinition,invoke:RigHandler){handlers.set(definition.name,{definition,invoke})},
      unregister(name:string){handlers.delete(name)},
    },
    async clear(skill:string,conversation:string){await rpc({op:'clear',skill,conversation})},
    run({onEvent,mcp,...request}:RigRequest) {
      const local=new Map(handlers);
      const callbacks=request.tools.flatMap(name=>local.has(name)?[local.get(name)!.definition]:[]);
      const start=rpc({...request,callbacks,mcp:!!mcp,op:'run'});
      let ended=false,cancelling=false;
      let cancellation:Promise<void>|undefined;
      function cancel(){
        cancelling=true;
        return cancellation??(cancellation=start.then(async({task})=>{
          if(!ended)await rpc({op:'cancel',task});
        }));
      }
      async function respond(task:string,event:Json) {
        if(ended||cancelling)return;
        const packet={op:'resolve',task,call:event.call};
        try {
          const fn=event.name==='mcp'?mcp:request.tools.includes(event.name)?local.get(event.name)?.invoke:undefined;
          if(!fn)throw Error('unavailable');
          const result=await fn(event.args);
          if(!ended&&!cancelling)await rpc({...packet,result:result??{}});
        }catch{
          if(!ended&&!cancelling)await rpc({...packet,failed:true}).catch(()=>{});
        }
      }
      const result=(async():Promise<RigResult>=>{
        const {task}=await start;
        try{
          for(;;){
            const {events}=await rpc({op:'poll',task});
            for(const event of events){
              onEvent?.(event);
              if(event.type==='call')void respond(task,event);
              if(event.type==='error'){ended=true;throw Error(event.code)}
              if(event.type==='done'){ended=true;return {text:event.text,artifacts:event.artifacts}}
            }
            await new Promise<void>(resolve=>setTimeout(resolve,events.length?30:180));
          }
        }finally{
          if(!ended)void cancel().catch(()=>{});
        }
      })();
      return {result,cancel};
    },
  };
}
