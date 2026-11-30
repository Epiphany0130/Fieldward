import {spawn} from 'node:child_process';
import http from 'node:http';
import fs from 'node:fs';
import {validateRun, terminate} from './pcm-e2e-checks.js';
const root=process.cwd(), sleep=ms=>new Promise(r=>setTimeout(r,ms));
const py=spawn('python3',['-u','pcm_demo.py'],{cwd:root+'/realtime-service',stdio:['pipe','pipe','pipe']}); let out='',err='',pyError; py.on('error', e => { pyError=e }); py.stdout.on('data',d=>out+=d); py.stderr.on('data',d=>err+=d);
const server=http.createServer((req,res)=>{const f=req.url==='/'?'pcm.html':req.url.slice(1); if(!['pcm.html','pcm-client.js'].includes(f)){res.writeHead(404).end();return} res.setHeader('Content-Type',f.endsWith('.js')?'text/javascript':'text/html');res.end(fs.readFileSync(root+'/realtime-service/browser-test/'+f))});
let chrome, dir;
try {
 await new Promise((resolve,reject)=>{server.once('error',reject);server.listen(0,'127.0.0.1',resolve)});
 for(let i=0;i<100&&!out.includes('Press Enter');i++) { if(pyError || py.exitCode!==null) throw Error('PCM server failed: '+(pyError?.message || err)); await sleep(50) }
 if(pyError) throw pyError; const port=Number(out.match(/port: (\d+)/)?.[1]); if(!port)throw Error('PCM server failed: '+err);
 py.stdin.write('\n'); for(let i=0;i<100&&!out.includes('Grant:');i++) { if(pyError || py.exitCode!==null) throw Error('PCM server exited: '+(pyError?.message || err)); await sleep(50) }
 const session=out.match(/Session: ([^\n]+)/)?.[1],grant=out.match(/Grant: ([^\n]+)/)?.[1]; if(!grant)throw Error('grant unavailable');
 dir=fs.mkdtempSync('/private/tmp/fieldward-chrome-');
 chrome=spawn(process.env.CHROME_PATH || '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome',['--headless=new','--autoplay-policy=no-user-gesture-required','--no-first-run','--no-default-browser-check','--remote-debugging-port=0','--user-data-dir='+dir,'about:blank'],{stdio:'ignore'});
 let chromeError; chrome.on('error', e => { chromeError=e });
 let debug; for(let i=0;i<200;i++){if(chromeError || chrome.exitCode!==null) throw Error('Chrome failed to start: '+(chromeError?.message || chrome.exitCode)); try{debug=Number(fs.readFileSync(dir+'/DevToolsActivePort','utf8').split('\n')[0]);break}catch{await sleep(50)}} if(!debug)throw Error('Chrome failed to start');
 const target=await (await fetch('http://127.0.0.1:'+debug+'/json/new?about:blank',{method:'PUT',signal:AbortSignal.timeout(5000)})).json();
 const ws=new WebSocket(target.webSocketDebuggerUrl); await new Promise((resolve,reject)=>{const timer=setTimeout(()=>reject(Error('CDP connection timeout')),5000);ws.onopen=()=>{clearTimeout(timer);resolve()};ws.onerror=()=>{clearTimeout(timer);reject(Error('CDP connection failed'))}}); let id=0,pending=new Map(),sent=[],received=[];
 const rejectPending=()=>{for(const p of pending.values()){clearTimeout(p.timer);p.reject(Error('CDP connection closed'))}pending.clear()}; ws.onclose=rejectPending; ws.onerror=rejectPending;
 ws.onmessage=e=>{const m=JSON.parse(e.data);if(m.id){const p=pending.get(m.id);pending.delete(m.id);if(!p)return;clearTimeout(p.timer);m.error?p.reject(Error(m.error.message)):p.resolve(m.result)} else if(m.method==='Network.webSocketFrameSent'||m.method==='Network.webSocketFrameReceived'){try{let data=JSON.parse(m.params.response.payloadData); (m.method.endsWith('Sent')?sent:received).push(data)}catch{}}};
 const call=(method,params={})=>new Promise((resolve,reject)=>{const n=++id;const timer=setTimeout(()=>{pending.delete(n);reject(Error('CDP timeout: '+method))},5000);pending.set(n,{resolve,reject,timer});try {ws.send(JSON.stringify({id:n,method,params}))} catch(e) {clearTimeout(timer);pending.delete(n);reject(e)}});
 const evaluate=async expression=>{const x=await call('Runtime.evaluate',{expression,awaitPromise:true,returnByValue:true});if(x.exceptionDetails)throw Error(x.exceptionDetails.text);return x.result.value};
 await call('Network.enable'); await call('Page.enable');
 await call('Page.addScriptToEvaluateOnNewDocument',{source:`window.__test={contexts:[],tracks:[]}; const AC=window.AudioContext; window.AudioContext=class extends AC {constructor(...a){super(...a);window.__test.contexts.push(this)}}; navigator.mediaDevices.getUserMedia=async()=>{const c=new AC();const d=c.createMediaStreamDestination();const o=c.createOscillator();o.frequency.value=440;o.connect(d);o.start();await c.resume();window.__test.synthetic={c,o};window.__test.tracks.push(...d.stream.getTracks());return d.stream};`});
 await call('Page.navigate',{url:'http://127.0.0.1:'+server.address().port+'/pcm.html'}); await sleep(700);
 await evaluate(`document.querySelector('[name=port]').value=${port};document.querySelector('[name=account]').value=1;document.querySelector('[name=session]').value=${JSON.stringify(session)};document.querySelector('[name=grant]').value=${JSON.stringify(grant)};document.querySelector('form').requestSubmit()`);
 for(let i=0;i<100;i++){if((await evaluate("document.querySelector('#status').textContent")).includes('已连接'))break;await sleep(100)}
 let status=await evaluate("document.querySelector('#status').textContent");if(!status.includes('已连接'))throw Error('connection: '+status);
 await evaluate("document.querySelector('#start').click()"); await sleep(700); await evaluate("document.querySelector('#end').click()");
 for(let i=0;i<100&&!received.some(x=>x.type==='turn_complete');i++) await sleep(100);
 if(!received.some(x=>x.type==='turn_complete'))throw Error('turn failed: '+await evaluate("document.querySelector('#status').textContent"));
 for(let i=0;i<100;i++){if((await evaluate("document.querySelector('#status').textContent")).includes('测试完成'))break;await sleep(100)}
 if(!(await evaluate("document.querySelector('#status').textContent")).includes('测试完成'))throw Error('page did not finish processing turn');
 await evaluate("document.querySelector('#start').click()");for(let i=0;i<50&&sent.filter(x=>x.type==='pcm_start').length<2;i++)await sleep(100);
 if(sent.filter(x=>x.type==='pcm_start').length!==2)throw Error('second turn did not start');
 await sleep(350);await evaluate("document.querySelector('#interrupt').click()");for(let i=0;i<50&&!received.some(x=>x.type==='interrupted');i++)await sleep(100);
 if(!received.some(x=>x.type==='interrupted'))throw Error('interrupt not acknowledged');
 await evaluate("document.querySelector('#stop').click(); __test.synthetic.o.stop(); __test.synthetic.c.close()");await sleep(300);
 const cleanup=await evaluate("({tracks:__test.tracks.map(t=>t.readyState),contexts:__test.contexts.map(c=>({state:c.state,rate:c.sampleRate})),syntheticState:__test.synthetic.c.state})");
 const chunks=sent.filter(x=>x.type==='pcm_chunk');const lengths=chunks.map(x=>Buffer.from(x.data,'base64').length);const nonzero=chunks.some(x=>Buffer.from(x.data,'base64').some(v=>v!==0));
 const frequency=validateRun({sent,received,cleanup});
 console.log(JSON.stringify({frequency,chrome:'headless',synthetic:'440 Hz oscillator',opened:received.some(x=>x.type==='opened'),starts:sent.filter(x=>x.type==='pcm_start').map(({encoding,sample_rate,channels})=>({encoding,sample_rate,channels})),chunks:lengths.length,chunkBytes:[...new Set(lengths)],nonzero,turnComplete:received.some(x=>x.type==='turn_complete'),audioChunks:received.filter(x=>x.type==='audio_chunk').length,interruptAcknowledged:received.some(x=>x.type==='interrupted'),closeSent:sent.some(x=>x.type==='close'),cleanup}));
 ws.close();
} finally {await terminate(chrome); await terminate(py); server.close(); if (dir) fs.rmSync(dir, {recursive:true, force:true});}
