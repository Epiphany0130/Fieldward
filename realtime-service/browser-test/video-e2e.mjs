import {spawn} from 'node:child_process';
import http from 'node:http';
import fs from 'node:fs';
import {terminate} from './pcm-e2e-checks.js';
const root=process.cwd(), sleep=ms=>new Promise(r=>setTimeout(r,ms));
const py=spawn('python3',['-u','video_demo.py'],{cwd:root+'/realtime-service',stdio:['pipe','pipe','pipe']}); let out='',err='',pyError; py.on('error', e => { pyError=e }); py.stdout.on('data',d=>out+=d); py.stderr.on('data',d=>err+=d);
const server=http.createServer((req,res)=>{const f=req.url==='/'?'pcm.html':req.url.slice(1); if(!['pcm.html','video-client.js'].includes(f)){res.writeHead(404).end();return} res.setHeader('Content-Type',f.endsWith('.js')?'text/javascript':'text/html');res.end(fs.readFileSync(root+'/realtime-service/browser-test/'+f))});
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
 ws.onmessage=e=>{const m=JSON.parse(e.data);if(m.id){const p=pending.get(m.id);pending.delete(m.id);if(!p)return;clearTimeout(p.timer);m.error?p.reject(Error(m.error.message)):p.resolve(m.result)} else if(m.method==='Network.webSocketFrameSent'||m.method==='Network.webSocketFrameReceived'){try{let data=JSON.parse(m.params.response.payloadData); (m.method.endsWith('Sent')?sent:received).push({...data,at:Date.now()})}catch{}}};
 const call=(method,params={})=>new Promise((resolve,reject)=>{const n=++id;const timer=setTimeout(()=>{pending.delete(n);reject(Error('CDP timeout: '+method))},5000);pending.set(n,{resolve,reject,timer});try {ws.send(JSON.stringify({id:n,method,params}))} catch(e) {clearTimeout(timer);pending.delete(n);reject(e)}});
 const evaluate=async expression=>{const x=await call('Runtime.evaluate',{expression,awaitPromise:true,returnByValue:true});if(x.exceptionDetails)throw Error(x.exceptionDetails.text);return x.result.value};
 await call('Network.enable'); await call('Page.enable');
 await call('Page.navigate',{url:'http://127.0.0.1:'+server.address().port+'/pcm.html'}); await sleep(700)
 await evaluate(`(async()=>{const {VideoClient}=await import('/video-client.js');window.test={constraints:[],tracks:[],advice:[]};const getMedia=async c=>{test.constraints.push(c);const canvas=document.createElement('canvas');canvas.width=canvas.height=100;const ctx=canvas.getContext('2d');ctx.fillStyle='#35a867';ctx.fillRect(0,0,100,100);const stream=canvas.captureStream(5);test.canvas=canvas;test.tracks.push(...stream.getTracks());return stream};let video;const sample=async stream=>{if(!video){video=document.createElement('video');video.muted=true;video.srcObject=stream;await video.play()}const canvas=document.createElement('canvas');canvas.width=canvas.height=100;const ctx=canvas.getContext('2d');ctx.drawImage(video,0,0,100,100);const rgba=ctx.getImageData(0,0,100,100).data,rgb=new Uint8Array(30000);for(let i=0,j=0;i<rgba.length;i+=4){rgb[j++]=rgba[i];rgb[j++]=rgba[i+1];rgb[j++]=rgba[i+2]}return {pixels:rgb,width:100,height:100}};window.client=new VideoClient({getMedia,makeSocket:u=>new WebSocket(u),sample,onAdvice:a=>test.advice.push(a),onStatus:s=>test.status=s})})()`)
 await evaluate(`client.connect(${JSON.stringify({port,account:1,session,grant,mode:'PHONE'})})`)
 for(let i=0;i<100&&!received.some(x=>x.type==='opened');i++)await sleep(50)
 if(!received.some(x=>x.type==='opened')||await evaluate('test.constraints.length')!==0)throw Error('PHONE requested device or failed')
 await evaluate('client.stop()');await sleep(200)
 const old=out.length;py.stdin.write('\n');for(let i=0;i<100&&!out.slice(old).includes('Grant:');i++)await sleep(50)
 const next=out.slice(old),session2=next.match(/Session: ([^\n]+)/)?.[1],grant2=next.match(/Grant: ([^\n]+)/)?.[1];if(!grant2)throw Error('second grant unavailable')
 await evaluate(`client.connect(${JSON.stringify({port,account:1,session:session2,grant:grant2,mode:'VIDEO'})})`)
 for(let i=0;i<140&&received.filter(x=>x.type==='advice').length<3;i++)await sleep(50)
 const frames=sent.filter(x=>x.type==='frame').map(x=>({at:x.at,bytes:Buffer.from(x.data,'base64').length}))
 await evaluate('client.interrupt()');const count=sent.filter(x=>x.type==='frame').length;await sleep(2300)
 const state=await evaluate(`({constraints:test.constraints,tracks:test.tracks.map(t=>t.readyState),advice:test.advice.length,status:test.status})`)
 if(state.constraints.length!==1||state.constraints[0].audio!==false||state.constraints[0].video!==true||!state.tracks.length||state.tracks.some(x=>x!=='ended')||frames.length<3||frames.some((f,i)=>f.bytes!==30000||(i&&f.at-frames[i-1].at<2000))||state.advice<3||sent.filter(x=>x.type==='frame').length!==count)throw Error('validation failed: '+JSON.stringify({state,frames}))
 console.log(JSON.stringify({synthetic:'canvas stream',phoneDeviceRequests:0,...state,frames:frames.length,intervals:frames.slice(1).map((f,i)=>f.at-frames[i].at),afterStop:0})); ws.close()
} finally {await terminate(chrome); await terminate(py); server.close(); if (dir) fs.rmSync(dir, {recursive:true, force:true, maxRetries:10, retryDelay:200});}
