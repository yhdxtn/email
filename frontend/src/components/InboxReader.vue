<script setup lang="ts">
import {onMounted,onBeforeUnmount,ref,shallowRef} from 'vue'
import {api,ApiFailure} from '../api'
import {safeSummary,when,type Summary} from './readerData'
const props=defineProps<{address:string;initial?:string}>()
const emit=defineEmits<{close:[];expired:[]}>()
const dialog=ref<HTMLDialogElement>(), list=shallowRef<Summary[]>([]), selected=shallowRef<Summary|null>(null)
const offset=ref(0), more=ref(false), plain=ref(''), password=ref(''), busy=ref(false), error=ref('')
const verify=ref(false), ready=ref(false)
let retry:undefined|(()=>Promise<void>), disposed=false
function clear(){password.value='';list.value=[];plain.value='';selected.value=null;retry=undefined}
async function perform(task:()=>Promise<void>){
  busy.value=true;error.value=''
  try{await task()}
  catch(e){
    if(disposed)return
    if(e instanceof ApiFailure&&e.status===401){clear();emit('expired');return}
    if(e instanceof ApiFailure&&e.code==='REAUTH_REQUIRED'){
      verify.value=true;plain.value='';list.value=[];selected.value=null;retry=task
    }else error.value=e instanceof Error?e.message:'暂时无法读取邮件。'
  }finally{busy.value=false}
}
async function authenticate(){
  const p=password.value;password.value=''
  await perform(async()=>{
    await api('/auth/reauth','POST',{password:p})
    if(disposed)return
    verify.value=false
    const task=retry;retry=undefined
    if(task)await task()
  })
}
async function read(id:string){
  const r=await api<{item:Summary;text:string}>('/console/message','POST',{address:props.address,id})
  if(disposed)return
  const item=safeSummary(r.item)
  if(item.protected||id!==item.id){error.value='此邮件的内容已保护。';return}
  selected.value=item
  plain.value=r.text||'邮件没有可显示的纯文本。'
}
async function page(start=0){
  const r=await api<{items:Summary[];more:boolean}>('/console/inbox','POST',{address:props.address,offset:start})
  if(disposed)return
  list.value=r.items.map(safeSummary);offset.value=start;more.value=r.more;ready.value=true
}
function back(){
  plain.value='';selected.value=null;error.value=''
  if(!list.value.length)void perform(()=>page(offset.value))
}
onMounted(()=>{
  dialog.value?.showModal()
  const id=props.initial
  void perform(()=>id?read(id):page())
})
onBeforeUnmount(()=>{disposed=true;clear();dialog.value?.close()})
</script>
<template>
<dialog ref="dialog" aria-label="查看收件箱" @cancel.prevent="emit('close')" @click.self="emit('close')">
 <section>
  <header>
    <div><small>收件箱 · 只读</small><h2>{{address}}</h2></div>
    <button aria-label="关闭收件箱" class="secondary" @click="emit('close')">关闭</button>
  </header>
  <div v-if="error" role="alert" class="notice danger">{{error}} <button v-if="!verify" class="quiet" @click="back">返回列表</button></div>
  <form v-if="verify" @submit.prevent="authenticate">
    <h3>验证管理员身份</h3><p>查看单个收件箱前，请确认你的管理员密码。验证在 5 分钟内有效。</p>
    <label>管理员密码<input v-model="password" type="password" autocomplete="current-password" required :disabled="busy"></label>
    <button type="submit" :disabled="busy">{{busy?'验证中…':'验证并继续'}}</button>
  </form>
  <div class="empty" v-else-if="busy">正在读取…</div>
  <article v-else-if="selected">
    <button class="quiet" @click="back">← 返回邮件列表</button>
    <h3>{{selected.subject}}</h3><div class="byline"><span>{{selected.sender}}</span><time>{{when(selected.receivedAt)}}</time></div>
    <div class="letter">{{plain}}</div>
  </article>
  <template v-else-if="ready">
    <div class="empty" v-if="!list.length">本页没有邮件。</div>
    <button class="message" v-for="(m,i) in list" :key="m.id||i" :disabled="m.protected" @click="perform(()=>read(m.id))">
      <span><b :class="{unread:m.unread}">{{m.subject}}</b><small v-if="m.sender">{{m.sender}}</small></span>
      <time>{{when(m.receivedAt)}}</time>
    </button>
    <div class="footer"><span>第 {{offset/20+1}} 页</span><button class="secondary" :disabled="!offset" @click="perform(()=>page(offset-20))">上一页</button><button class="secondary" :disabled="!more" @click="perform(()=>page(offset+20))">下一页</button></div>
  </template>
  <p class="help" v-if="!verify">仅显示可安全预览的文本。认证邮件、链接和附件等内容会隐藏。查看不会更改已读状态。</p>
 </section>
</dialog>
</template>
<style scoped>
dialog{border:0;border-radius:15px;max-height:88dvh;padding:0;width:min(760px,94vw);background:#fff;color:#182f46;overscroll-behavior:contain;box-shadow:0 20px 90px #12293f3b}
dialog::backdrop{background:#102c4390}
header,.byline,.footer,.message{display:flex;align-items:center;gap:12px;justify-content:space-between}
header{padding:18px 23px;position:sticky;top:0;background:#fff;z-index:1;border-bottom:1px solid var(--line)}
header h2{font-size:17px;margin:3px 0 0;overflow-wrap:anywhere}header button{flex-shrink:0}
small,.byline,.help,time{color:#5c7083;font-size:12px}
form,article,.empty{padding:22px 24px;overflow-wrap:anywhere}
form input{margin-bottom:18px}form{max-width:500px;margin:auto}
h3{margin:8px 0 14px;font-size:18px;line-height:1.5}
article .quiet{padding:0;margin-bottom:15px}
.byline{padding-bottom:16px;border-bottom:1px solid var(--line);flex-wrap:wrap}
.letter{white-space:pre-wrap;font-size:15px;line-height:1.8;margin-top:16px;overflow-wrap:anywhere}
.message{width:100%;text-align:left;border:0;border-bottom:1px solid #e6edf3;border-radius:0;background:white;color:inherit;padding:13px 24px}
.message:hover:not(:disabled){background:#edf8f6}
.message:disabled{opacity:1;background:#f8fafb;color:#617483}
.message span{min-width:0}
.message b,.message small{display:block;text-overflow:ellipsis;white-space:nowrap;overflow:hidden;max-width:100%;font-weight:400}
.message b.unread{font-weight:650}
time{flex:none;font-weight:400}
.footer{justify-content:flex-end;padding:13px 22px;font-size:13px}
.footer button,header button{font-size:13px;padding:7px 12px}
.help{padding:12px 22px;margin:0;background:#f4f7f9}
.notice{margin:18px}
@media(max-width:610px){header,.message,form,article,.footer,.help{padding:14px}header h2{font-size:14px}.message{gap:6px}.message time{font-size:11px}}
</style>
