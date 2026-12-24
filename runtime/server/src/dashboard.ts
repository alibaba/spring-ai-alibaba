// A static sign-in shell. Credentials never enter URLs, local storage, or HTML.
export const dashboard = (nonce: string) => String.raw`<!doctype html>
<html lang="zh-CN"><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>Agent Runtime · 运行观测</title>
<style nonce="${nonce}">
*{box-sizing:border-box}body{margin:0 auto;max-width:1160px;padding:38px 22px;background:#f6f8fa;color:#142638;font:15px/1.6 system-ui,sans-serif}
header,form,.row{display:flex;align-items:center;gap:10px;flex-wrap:wrap}header,.row{justify-content:space-between}
section,article{background:white;border:1px solid #dce4ea;padding:20px;border-radius:14px;overflow:auto}
section{margin-top:18px}h1,h2,p{margin:0}h1{font-size:27px}h2{font-size:18px}small,#state,th{color:#55697c;font-weight:500}
small{letter-spacing:.15em;font-weight:700;color:#007468}#state{margin:15px 0}
input,button{padding:10px 12px;border:1px solid #c9d5dd;border-radius:8px;font:inherit;max-width:100%}
button{background:#00675c;border-color:#00675c;color:white;cursor:pointer}button:hover{background:#00483e}
#stats{display:grid;grid-template-columns:repeat(auto-fit,minmax(145px,1fr));gap:10px}
article b{font-size:26px;display:block;font-variant-numeric:tabular-nums}table{border-collapse:collapse;width:100%;text-align:left;margin-top:12px;white-space:nowrap}
th,td{border-top:1px solid #edf1f5;padding:10px 9px}td{font:13px/1.6 ui-monospace,monospace}#info{margin-top:16px;overflow-wrap:anywhere}#more{margin-top:12px}
</style>
<header><div><small>AGENT RUNTIME</small><h1>运行观测</h1></div><form id="connect">
<input id="key" aria-label="Runtime admin token" placeholder="Runtime admin token" type="password" autocomplete="off" required><button>连接 / 刷新</button></form></header>
<p id="state" role="status">输入管理员令牌查看当前租户。连接后每 10 秒刷新。</p>
<div id="stats"></div><section><h2>Worker 实例</h2><table id="workers"></table></section>
<section><div class="row"><h2>任务诊断</h2><form id="search"><input id="session" placeholder="Session ID" aria-label="Session ID" required>
<input id="turn" placeholder="Turn ID" aria-label="Turn ID" required><button>查询</button></form></div>
<p id="info" role="status"></p><table id="events"></table><button id="more" hidden>加载更多</button></section>
<script nonce="${nonce}">
const el=id=>document.getElementById(id),node=(name,value)=>{const n=document.createElement(name);n.textContent=value??"—";return n};
const row=(values,head=false)=>{const r=document.createElement("tr");for(const v of values)r.append(node(head?"th":"td",v));return r};
let token="",next,interval,query;
async function read(path,data){
 const auth=token;
 const r=await fetch(path,{method:data?"POST":"GET",headers:{Authorization:"Bearer "+auth,"Content-Type":"application/json"},
 body:data?JSON.stringify({version:"agentrt.v1",data}):undefined,cache:"no-store",redirect:"error"});
 if(!r.ok)throw Error(r.status===401||r.status===403?"访问被拒绝，请检查令牌。":"查询失败 · HTTP "+r.status);
 const x=await r.json();if(auth!==token)throw Error("凭据已切换");return x;
}
async function refresh(){
 try{
 const {instances,gauges:g,time}=await read("/metrics");
 const cards=[["在线实例",g.workers_online],["执行中 / 空闲",g.worker_busy+" / "+g.worker_free],["待派发",g.dispatch_due],["最大延迟 (s)",g.dispatch_lag_seconds],["模型重试",g.model_retries],["模型 Tokens",g.model_tokens]];
 el("stats").replaceChildren(...cards.map(([label,v])=>{const a=node("article",label);a.append(node("b",v));return a}));
 el("workers").replaceChildren(row(["实例","角色","版本","状态","占用 / 容量","最近心跳"],true),...instances.map(w=>row([w.instanceId,w.harness||w.role,w.version,!w.online?"离线":w.draining?"排空中":"在线",w.busy+" / "+w.capacity,new Date(w.heartbeat).toLocaleTimeString()])));
 el("state").textContent="最近更新  "+new Date(time).toLocaleString()+"  ·  每 10 秒刷新";
 }catch(e){el("state").textContent=e.message;el("stats").replaceChildren();el("workers").replaceChildren()}
}
async function lookup(after){
 const requested=query;
 try{
 const {data:d}=await read("/v1/admin/diagnostics",{...query,after});
 if(requested!==query)return;
 el("info").textContent=[d.status+" / "+d.phase+(d.reason?" · "+d.reason:""),"Trace "+(d.traceId||"—"),"模型重试 "+d.retries,...d.tools.map(t=>t.execution+" · "+t.status)].join("   ·   ");
 if(!after)el("events").replaceChildren(row(["序号","时间","事件","执行标识","耗时 (ms)"],true));
 for(const e of d.events)el("events").append(row([e.seq,new Date(e.at).toLocaleTimeString(),e.type,e.executionId||e.instanceId||e.runId||e.dispatchId,e.queueMs??e.deliveryMs]));
 next=d.next;el("more").hidden=!next;
 }catch(e){el("info").textContent=e.message}
}
el("connect").onsubmit=e=>{e.preventDefault();clearInterval(interval);token=el("key").value;query=null;el("events").replaceChildren();el("more").hidden=true;el("info").textContent="";refresh();interval=setInterval(refresh,10000)};
el("search").onsubmit=e=>{e.preventDefault();query={sessionId:el("session").value.trim(),turnId:el("turn").value.trim()};el("events").replaceChildren();el("more").hidden=true;lookup(0)};
el("more").onclick=()=>lookup(next);
</script></html>`;
