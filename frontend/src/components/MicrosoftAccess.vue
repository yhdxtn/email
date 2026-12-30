<script setup lang="ts">
import {ref,onMounted,onBeforeUnmount,computed} from 'vue'
import {api,ApiFailure} from '../api'
type Setup={clientId?:string;configured:boolean;redirectUri:string}
const props=defineProps<{action:'settings'|'connect'|'disconnect';id?:string}>()
const emit=defineEmits<{expired:[];close:[];saved:[message:string]}>()
const modal=ref<HTMLDialogElement>(), app=ref<Setup>()
const appId=ref(''),secret=ref(''),password=ref('')
const busy=ref(false),verify=ref(false),error=ref(''),copied=ref(false)
let disposed=false
const settings=computed(()=>props.action==='settings')
const heading=computed(()=>verify.value?'确认管理员身份':settings.value?'配置微软应用':props.action==='disconnect'?'断开邮箱连接':'连接微软邮箱')
function close(){
  if(busy.value)return
  emit('close')
}
function clear(){secret.value='';password.value=''}
function handle(e:unknown){
  if(disposed)return
  if(e instanceof ApiFailure&&e.status===401){clear();emit('expired');return}
  if(e instanceof ApiFailure&&e.code==='REAUTH_REQUIRED'){verify.value=true;return}
  error.value=e instanceof Error?e.message:'请求失败，请稍后重试。'
}
async function load(){
  error.value='';busy.value=true
  try{
    const r=await api<Setup>('/console/microsoft/app')
    if(disposed)return
    app.value=r;appId.value=r.clientId||''
  }catch(e){handle(e)}
  finally{busy.value=false}
}
async function submit(){
  if(busy.value)return
  error.value='';busy.value=true
  try{
    if(verify.value){
      const value=password.value;password.value=''
      await api('/auth/reauth','POST',{password:value})
      if(disposed)return
      verify.value=false
    }
    if(settings.value){
      await api('/console/microsoft/app','POST',{clientId:appId.value.trim(),secret:secret.value.trim()})
      clear()
      if(!disposed)emit('saved','应用配置已保存。点击邮箱旁的「连接」，在微软页面完成首次授权。')
    }else if(props.action==='disconnect'){
      await api('/console/microsoft/disconnect','POST',{id:props.id})
      if(!disposed)emit('saved','已断开此账号与当前管理员的连接。')
    }else{
      const r=await api<{url:string}>('/console/microsoft/link','POST',{id:props.id})
      if(disposed)return
      const to=new URL(r.url)
      if(to.origin!=='https://login.microsoftonline.com'||to.pathname!=='/consumers/oauth2/v2.0/authorize')
        throw new Error('无法验证微软授权地址。')
      window.location.assign(to.href)
    }
  }catch(e){handle(e)}
  finally{busy.value=false}
}
async function copy(){
  if(!app.value)return
  try{await navigator.clipboard.writeText(app.value.redirectUri);copied.value=true}
  catch{error.value='请选中回调地址并复制。'}
}
onMounted(()=>{
  modal.value?.showModal()
  if(settings.value)void load()
  else if(props.action==='connect')void submit()
})
onBeforeUnmount(()=>{disposed=true;clear();modal.value?.close()})
</script>
<template>
 <dialog ref="modal" :aria-label="heading" @cancel.prevent="close" @click.self="close">
  <form @submit.prevent="submit">
   <h2>{{heading}}</h2>
   <div v-if="error" class="notice danger" role="alert">{{error}}</div>
   <template v-if="verify">
    <p>这项操作需要近期验证。验证完成后将继续。</p>
    <label>管理员密码<input type="password" autocomplete="current-password" required v-model="password" :disabled="busy"></label>
   </template>
   <template v-else-if="settings">
    <p v-if="!app">{{busy?'正在读取应用配置…':'无法读取应用配置。'}}</p>
    <template v-else>
     <p>配置一次即可供后台使用。每位管理员只能查看自己已获授权的邮箱。</p>
     <div class="guide">
      <strong>在 <a href="https://entra.microsoft.com/#view/Microsoft_AAD_RegisteredApps/ApplicationsListBlade" target="_blank" rel="noopener noreferrer">Microsoft Entra 应用注册 ↗</a> 中设置</strong>
      <ol>
       <li>新建或选择支持个人 Microsoft 账号的应用。</li>
       <li>平台选 <b>Web</b>，添加以下重定向 URI。</li>
      </ol>
      <div class="copy"><code>{{app.redirectUri}}</code><button type="button" class="quiet" @click="copy">{{copied?'已复制':'复制'}}</button></div>
      <ol start="3">
       <li>选择 Microsoft Graph 委托权限 <b>User.Read</b>、<b>Mail.ReadBasic</b> 和 <b>offline_access</b>。</li>
       <li>从概述复制应用 ID，在「证书和密码」新建客户端密码，复制其<b>值</b>。</li>
      </ol>
     </div>
     <label>应用 ID<input required v-model="appId" :disabled="busy" autocomplete="off" placeholder="应用程序（客户端）ID" maxlength="36" minlength="36"></label>
     <label>客户端密码值<input type="password" v-model="secret" minlength="12" maxlength="512" required autocomplete="new-password" :disabled="busy" :placeholder="app.configured?'已配置。如需更新请填写新值':'请填写应用的客户端密码值'"></label>
     <p class="hint">密钥在服务端加密保存。请勿填写邮箱密码。授权仅用于读取邮件基本信息。</p>
    </template>
   </template>
   <p v-else-if="action==='disconnect'">断开后将停止显示此邮箱的来信。邮件和账号资料会保留，再次连接时需重新授权。</p>
   <p v-else>即将前往微软登录页，请选择所选邮箱的主账号。授权后，当前管理员可以查看主题、发件人、时间和未读状态。</p>
   <div class="actions">
    <button type="button" class="secondary" :disabled="busy" @click="close">取消</button>
    <button type="button" v-if="settings&&!app&&!verify" :disabled="busy" @click="load">重试</button>
    <button type="submit" v-else :disabled="busy">{{busy?'处理中…':verify?'验证并继续':settings?'保存配置':action==='disconnect'?'确认断开':'前往微软授权'}}</button>
   </div>
  </form>
 </dialog>
</template>
<style scoped>
dialog{width:min(550px,94vw);max-height:90dvh;padding:0;border:none;border-radius:15px;color:#1d344b}
dialog::backdrop{background:#0d233c70}
form{display:grid;gap:15px;padding:24px;font-size:14px}
h2,p{margin:0}h2{font-size:20px}p,.guide{color:#506479;line-height:1.65}
.guide{background:#f3f7fa;border-radius:10px;padding:14px;font-size:13px}
.guide a{color:#006e68}.guide ol{padding-left:20px;margin:6px 0 0}.guide li+li{margin-top:4px}
.hint{font-size:12px}.copy,.actions{display:flex;align-items:center;gap:8px}.copy{background:white;border-radius:6px;padding:6px 8px;margin-top:7px}
code{flex:1;overflow-wrap:anywhere;user-select:all;font-size:12px;color:#184360}.copy button{flex:none;padding:5px}
.actions{justify-content:flex-end;margin-top:3px}.actions button{font-size:14px}
@media(max-width:500px){form{gap:12px;padding:16px}.guide{padding:10px}.copy{flex-wrap:wrap}}
</style>
