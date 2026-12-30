export type Summary={id:string;sender:string;subject:string;receivedAt:number;unread:boolean;protected:boolean}
export type Recent={address:string;latest:Summary|null}
export function safeSummary(s:Summary):Summary{
  const blocked = s.protected!==false || /登录|验证|校验码|认证|一次性|\b(?:login|totp|mfa|2fa)\b|动态口令|登录码|密码重置|安全码|验证身份|one.time|verify|verification|authenticat|sign.in|password|passcode|\botp\b|[0-9]{4,}/iu.test(s.subject+' '+s.sender)
  return {id:blocked?'':s.id,subject:blocked?'内容已保护':(s.subject||'（无主题）'),sender:blocked?'':s.sender,
    receivedAt:s.receivedAt,unread:s.unread,protected:blocked}
}
export function when(ms:number){
  const dt=new Date(ms)
  if(!ms||!Number.isFinite(dt.getTime()))return '时间未知'
  return dt.toLocaleString('zh-CN',{year:dt.getFullYear()!==new Date().getFullYear()?'numeric':undefined,month:'2-digit',day:'2-digit',hour:'2-digit',minute:'2-digit',hour12:false})
}
