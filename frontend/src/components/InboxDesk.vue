<script setup lang="ts">
import {computed,ref,shallowRef,watch,onBeforeUnmount} from 'vue'
import {api,ApiFailure} from '../api'
import {safeSummary,when,type Recent} from './readerData'
type Account={address:string;starred:boolean;groupName:string|null;state:string}
const props=defineProps<{refreshKey:number}>()
const emit=defineEmits<{expired:[];inbox:[address:string,id?:string]}>()
const rows=shallowRef<Account[]>([]),data=shallowRef<Recent[]>([])
const busy=ref(false),error=ref(''),query=ref(''),group=ref(''),stars=ref(false),page=ref(1), showEmpty=ref(false)
const activity=shallowRef<Map<string,number>|null>(null)
const groups=computed(()=>Array.from(new Set(rows.value.map(r=>r.groupName).filter((s):s is string=>!!s))).sort())
const filtered=computed(()=>rows.value.filter(r=>(!stars.value||r.starred)&&(!group.value||r.groupName===group.value)
  &&(showEmpty.value||!activity.value||activity.value.has(r.address))
  &&r.address.toLowerCase().includes(query.value.trim().toLowerCase())))
const count=30
const last=computed(()=>Math.max(1,Math.ceil(filtered.value.length/count)))
const batch=computed(()=>filtered.value.slice((page.value-1)*count,page.value*count))
const visible=computed(()=>data.value.filter(r=>showEmpty.value||r.latest))
let seq=0, timer:number|undefined, disposed=false, directory=0
function fail(e:unknown){
  if(e instanceof ApiFailure&&e.status===401)emit('expired')
  else error.value=e instanceof Error?e.message:'无法读取来信，请重试。'
}
async function load(){
  const v=++directory;seq++;clearTimeout(timer)
  busy.value=true;error.value='';data.value=[]
  try{
    const [r,order]=await Promise.all([
      api<{items:Account[]}>('/console/mailboxes'),
      api<{addresses:string[]}>('/console/activity').catch((e:unknown)=>{
        if(e instanceof ApiFailure&&[401,403].includes(e.status))throw e
        return null
      })
    ])
    if(disposed||v!==directory)return
    const ranks=order&&Array.isArray(order.addresses)?new Map(order.addresses.map((a,i)=>[a,i])):null
    activity.value=ranks
    const active=r.items.filter(i=>i.state==='active').reverse()
    if(ranks)active.sort((a,b)=>(ranks.get(a.address)??Infinity)-(ranks.get(b.address)??Infinity))
    rows.value=active
    page.value=Math.min(last.value,page.value)
  }catch(e){if(!disposed&&v===directory){busy.value=false;fail(e)}}
}
watch([query,group,stars,showEmpty],()=>{page.value=1})
watch(batch,value=>{
  const generation=++seq
  data.value=[];error.value='';busy.value=value.length>0
  clearTimeout(timer)
  if(!value.length)return
  timer=window.setTimeout(async()=>{
    try{
      const r=await api<{items:Recent[]}>('/console/recent','POST',{addresses:value.map(i=>i.address)})
      if(disposed||generation!==seq)return
      const results=new Map(r.items.map(i=>[i.address,i.latest]))
      data.value=value.map(i=>{
        const msg=results.get(i.address)
        return {address:i.address,latest:msg?safeSummary(msg):null}
      }).sort((a,b)=>(b.latest?.receivedAt||0)-(a.latest?.receivedAt||0))
    }catch(e){if(!disposed&&generation===seq)fail(e)}
    finally{if(generation===seq)busy.value=false}
  },260)
})
watch(()=>props.refreshKey,load,{immediate:true})
onBeforeUnmount(()=>{disposed=true;seq++;clearTimeout(timer)})
</script>
<template>
  <section class="panel inbox" :aria-busy="busy">
    <div class="tools">
      <div class="buttons"><button :aria-pressed="!stars" @click="stars=false">全部邮箱</button><button :aria-pressed="stars" @click="stars=true">我的收藏</button></div>
      <select v-model="group" aria-label="邮箱分组"><option value="">全部分组</option><option v-for="g in groups" :key="g">{{g}}</option></select>
      <input v-model="query" type="search" aria-label="搜索收件邮箱" placeholder="搜索收件邮箱">
    </div>
    <div class="scope"><span>{{activity?'按来信时间从新到旧排列，每个邮箱显示最新一封':'暂时无法汇总全部邮箱，当前按本页来信时间排序'}}</span>
      <label><input type="checkbox" v-model="showEmpty">显示暂无邮件的邮箱</label>
    </div>
    <div v-if="error" class="notice danger" role="alert">{{error}} <button class="quiet" @click="load">重试</button></div>
    <div v-else-if="busy" class="empty">正在读取最近来信…</div>
    <div v-else-if="!visible.length" class="empty">{{!filtered.length?'没有符合条件的来信。':'本页邮箱暂无来信。'}}<button v-if="filtered.length&&!showEmpty" class="quiet" @click="showEmpty=true">显示邮箱</button></div>
    <template v-else>
      <div class="mail headings"><span>收件邮箱</span><span>最近来信</span><span>收件时间</span></div>
      <div class="mail" v-for="r in visible" :key="r.address">
        <button class="recipient" @click="emit('inbox',r.address)">{{r.address}}</button>
        <button v-if="r.latest&&!r.latest.protected" class="summary" @click="emit('inbox',r.address,r.latest.id)">
          <span :class="{newmail:r.latest.unread}">{{r.latest.subject}}</span><small>{{r.latest.sender}}</small>
        </button>
        <span v-else class="muted">{{r.latest?'内容已保护':'暂无来信'}}</span>
        <time>{{r.latest?when(r.latest.receivedAt):'—'}}</time>
      </div>
    </template>
    <div class="pager"><span>第 {{filtered.length?(page-1)*count+1:0}}–{{Math.min(page*count,filtered.length)}} 个邮箱，共 {{filtered.length}} 个</span>
      <div><button class="secondary" :disabled="page<=1" @click="page--">上一页</button>
      <span>{{page}} / {{last}}</span>
      <button class="secondary" :disabled="page>=last" @click="page++">下一页</button></div></div>
  </section>
</template>
<style scoped>
.inbox{container-type:inline-size;color:#172f48}
.tools,.scope,.pager,.buttons,.pager div{display:flex;align-items:center;gap:10px;flex-wrap:wrap}
.tools,.scope,.pager{padding:16px 20px}
.tools{border-bottom:1px solid var(--line)}
.tools select,.tools input{max-width:235px;width:auto;font-size:14px;padding:8px 11px}
.tools .buttons{margin-right:auto;gap:0;border-radius:9px;background:#f0f4f7;padding:4px}
.buttons button,.mail button{padding:6px 11px;background:transparent;color:#536b7d;border:none;font-size:13px}
.buttons button[aria-pressed=true]{color:#06635f;background:white;box-shadow:0 1px 4px #0048391a}
.scope,.pager{justify-content:space-between;color:#576c80;font-size:13px;padding-block:11px}
.scope label{display:flex;flex-direction:row;align-items:center;font-weight:400;gap:8px}
.scope input{width:16px;height:16px;margin:0;accent-color:#087870}
.mail{display:grid;grid-template-columns:minmax(0,35%) minmax(0,1fr) 116px;align-items:center;gap:13px;padding:12px 20px;border-bottom:1px solid #e8edf1}
.mail.headings{background:#f6f8fa;font-size:13px;color:#476073;font-weight:600}
.mail button{padding:0;text-align:left;font-weight:500;color:#183751;font-size:14px;overflow-wrap:anywhere}
.mail .recipient{color:#086c68}.mail button:hover{text-decoration:underline}
.mail small,.mail .summary span{display:block;white-space:nowrap;overflow:hidden;text-overflow:ellipsis;max-width:100%}
.mail time,.mail small{font-size:12px;color:#576c80}
.newmail{font-weight:650}.newmail:before{content:'';display:inline-block;width:7px;height:7px;background:#087870;border-radius:100%;margin:0 6px 2px 0}
.empty{text-align:center;padding:50px 10px;color:#546c7e}
.pager button{padding:6px 11px;font-size:13px}
@container(max-width:660px){.mail.headings{display:none}.mail{grid-template-columns:minmax(0,1fr) auto;padding:13px;gap:6px}.mail time{grid-column:2;grid-row:1}.summary,.mail .muted{grid-column:1/-1}.tools,.pager,.scope{padding:12px}.tools .buttons{margin-right:25%}.tools select{max-width:42%}.tools input{min-width:0;flex:1}.scope{font-size:12px}.mail .recipient{font-size:13px}}
</style>
