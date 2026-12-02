import type { Env } from "./types.ts";

interface ServiceAccount { project_id:string; client_email:string; private_key:string }
let cached:{token:string;expiresAt:number}|null=null;

function b64url(value:string|Uint8Array){const bytes=typeof value==="string"?new TextEncoder().encode(value):value;let binary="";for(const b of bytes)binary+=String.fromCharCode(b);return btoa(binary).replace(/\+/g,"-").replace(/\//g,"_").replace(/=+$/,"");}
function pemBytes(pem:string){const b64=pem.replace(/-----[^-]+-----/g,"").replace(/\s/g,"");return Uint8Array.from(atob(b64),c=>c.charCodeAt(0));}
async function accessToken(account:ServiceAccount){
  const now=Math.floor(Date.now()/1000);if(cached&&cached.expiresAt>now+60)return cached.token;
  const header=b64url(JSON.stringify({alg:"RS256",typ:"JWT"}));const claim=b64url(JSON.stringify({iss:account.client_email,scope:"https://www.googleapis.com/auth/firebase.messaging",aud:"https://oauth2.googleapis.com/token",iat:now,exp:now+3600}));const unsigned=`${header}.${claim}`;
  const key=await crypto.subtle.importKey("pkcs8",pemBytes(account.private_key),{name:"RSASSA-PKCS1-v1_5",hash:"SHA-256"},false,["sign"]);
  const signature=await crypto.subtle.sign("RSASSA-PKCS1-v1_5",key,new TextEncoder().encode(unsigned));const assertion=`${unsigned}.${b64url(new Uint8Array(signature))}`;
  const response=await fetch("https://oauth2.googleapis.com/token",{method:"POST",headers:{"Content-Type":"application/x-www-form-urlencoded"},body:new URLSearchParams({grant_type:"urn:ietf:params:oauth:grant-type:jwt-bearer",assertion})});
  if(!response.ok)throw new Error(`fcm_oauth_${response.status}`);const payload=await response.json() as {access_token?:string;expires_in?:number};if(!payload.access_token)throw new Error("fcm_oauth_invalid");
  cached={token:payload.access_token,expiresAt:now+(payload.expires_in??3600)};return cached.token;
}

export async function sendWakeHints(env:Env):Promise<void>{
  if(!env.FCM_SERVICE_ACCOUNT_JSON)return;
  const account=JSON.parse(env.FCM_SERVICE_ACCOUNT_JSON) as ServiceAccount;if(!account.project_id||!account.client_email||!account.private_key)throw new Error("invalid_fcm_service_account");
  const token=await accessToken(account);const devices=await env.ALARM_DB.prepare("SELECT push_token FROM devices WHERE revoked_at IS NULL AND push_token IS NOT NULL LIMIT 10").all<{push_token:string}>();
  await Promise.all(devices.results.map(async row=>{const response=await fetch(`https://fcm.googleapis.com/v1/projects/${encodeURIComponent(account.project_id)}/messages:send`,{method:"POST",headers:{Authorization:`Bearer ${token}`,"Content-Type":"application/json"},body:JSON.stringify({message:{token:row.push_token,data:{kind:"alarm_state_changed"}}})});if(!response.ok&&response.status!==404)throw new Error(`fcm_send_${response.status}`);}));
}

