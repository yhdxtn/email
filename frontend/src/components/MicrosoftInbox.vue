<script setup lang="ts">
import { onBeforeUnmount, onMounted, ref, shallowRef, watch } from 'vue'
import { api, ApiFailure } from '../api'
import { safeSummary, when, type Summary } from './readerData'

const props = defineProps<{ id: string; email: string }>()
const emit = defineEmits<{ close: []; expired: [] }>()
const messages = {
  unlinked: '此邮箱尚未连接，请返回列表连接微软账号。',
  reauth: '授权已失效，请返回列表重新连接。',
  unavailable: '暂时无法读取收件夹，请稍后重试。',
  throttled: '读取过于频繁，请稍后重试。',
}
type Inbox = { status: 'ok' | 'empty' | keyof typeof messages; items: Summary[] }
type Preview = Pick<Summary, 'sender' | 'subject' | 'receivedAt' | 'unread'>

const dialog = ref<HTMLDialogElement>()
const entries = shallowRef<(Preview | null)[]>([])
const busy = ref(false), error = ref('')
let sequence = 0, closed = false

function discard() {
  closed = true
  sequence++
  entries.value = []
  error.value = ''
  busy.value = false
  if (dialog.value?.open) dialog.value.close()
}
function close() {
  discard()
  emit('close')
}

async function load() {
  if (closed) return
  const request = ++sequence
  busy.value = true
  error.value = ''
  entries.value = []
  try {
    const result = await api<Inbox>('/console/microsoft/inbox', 'POST', {id: props.id})
    if (request !== sequence || result.status === 'empty') return
    if (result.status !== 'ok') {
      error.value = messages[result.status] || messages.unavailable
      return
    }
    entries.value = result.items.slice().sort((a, b) => b.receivedAt - a.receivedAt).slice(0, 20).map(item => {
      const safe = safeSummary(item)
      if (safe.protected) return null
      const {sender, subject, receivedAt, unread} = safe
      return {sender, subject, receivedAt, unread}
    })
  } catch (e) {
    if (request !== sequence) return
    if (e instanceof ApiFailure && e.status === 401) {
      discard()
      emit('expired')
    } else error.value = messages.unavailable
  } finally {
    if (request === sequence) busy.value = false
  }
}

watch(() => props.id, load, {immediate: true})
onMounted(() => dialog.value?.showModal())
onBeforeUnmount(discard)
</script>

<template>
  <dialog ref="dialog" aria-label="微软邮箱收件夹" @cancel.prevent="close" @click.self="close">
    <section>
      <header>
        <div>
          <small>收件夹 · 最近 20 封 · 只读</small>
          <h2>{{ email }}</h2>
        </div>
        <button class="quiet" :disabled="busy" @click="load">{{ error ? '重试' : '刷新' }}</button>
        <button class="secondary" aria-label="关闭收件夹" @click="close">关闭</button>
      </header>
      <p v-if="error" role="alert" class="notice warning">{{ error }}</p>
      <p v-else-if="busy || !entries.length" class="blank" role="status">{{ busy ? '正在读取收件夹…' : '暂无邮件' }}</p>
      <ol v-else>
        <li v-for="(mail, index) in entries" :key="index" class="message" :class="{protected: !mail}">
          <template v-if="mail">
            <div class="topic">
              <span v-if="mail.unread" class="mark">未读</span>
              <span dir="auto" :class="{unread: mail.unread}">{{ mail.subject }}</span>
            </div>
            <small dir="auto">{{ mail.sender || '未知发件人' }}</small>
            <time>{{ when(mail.receivedAt) }}</time>
          </template>
          <template v-else>内容已保护</template>
        </li>
      </ol>
    </section>
  </dialog>
</template>

<style scoped>
dialog {width:min(700px,94vw);max-height:88dvh;padding:0;border:0;border-radius:15px;background:#fff;color:#172f48;box-shadow:0 20px 90px #12293f3b;overscroll-behavior:contain}
dialog::backdrop {background:#102c4390}
header {display:flex;align-items:center;gap:10px;padding:17px 22px;position:sticky;top:0;z-index:1;background:#fff;border-bottom:1px solid var(--line)}
header div {flex:1;min-width:0}
h2 {margin:3px 0 0;font-size:17px;overflow-wrap:anywhere}
button {padding:7px 12px;font-size:13px}
small,time,.protected,.blank {font-size:13px;color:#586e81}
.notice {margin:16px 22px}
.blank {margin:0;text-align:center;padding:50px 18px}
ol {list-style:none;padding:0;margin:0}
.message {display:grid;grid-template-columns:minmax(0,1fr) auto;align-items:center;gap:3px 14px;padding:13px 22px;overflow-wrap:anywhere}
.message + .message {border-top:1px solid #e6edf3}
.topic {display:flex;align-items:baseline;gap:7px;font-size:14px}
.unread {font-weight:650}
.mark {flex:none;background:#e1f5f1;color:#076961;font-size:11px;padding:1px 6px;border-radius:5px}
.message small {grid-column:1}
time {grid-area:1/2/3/3;font-size:12px;font-variant-numeric:tabular-nums}
.protected {display:block;background:#f8fafb}
@media(max-width:550px) {
  header,.message {padding:13px 15px}
  h2 {font-size:14px}
  header {gap:4px}
  button {padding:6px 8px}
  small,time {font-size:12px}
  .topic {grid-column:1/-1}
  time {grid-row:2}
}
</style>
