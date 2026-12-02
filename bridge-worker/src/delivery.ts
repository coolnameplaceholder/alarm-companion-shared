/** Canonical delivery. Urgency is a requested intent, not a second stored truth. */
export type Mode = "loud" | "vibrate" | "silent";
export type AlertPolicy = "none" | "vibrate" | "gentle" | "urgent" | "legacy_silent";
export type Urgency = "high" | "low" | "no_urgency";

export interface DeliveryRequest {
  entity_kind?: "event" | "reminder";
  urgency?: Urgency;
  calendar_only?: boolean;
  mode?: Mode;
  alert_policy?: AlertPolicy;
}

export function policyForLegacyMode(mode:Mode):AlertPolicy {
  return mode==="loud"?"urgent":mode==="vibrate"?"vibrate":"legacy_silent";
}

export function legacyModeForPolicy(policy:AlertPolicy):Mode {
  return policy==="vibrate"?"vibrate":policy==="legacy_silent"||policy==="none"?"silent":"loud";
}

export function effectiveUrgency(policy:AlertPolicy):Urgency|null {
  return policy==="urgent"?"high":policy==="gentle"?"low":policy==="vibrate"?"no_urgency":null;
}

/** Omitted edits preserve delivery; new Events are calendar-only and Reminders vibrate. */
export function resolveDelivery(request:DeliveryRequest,current?:AlertPolicy):{mode:Mode;alert_policy:AlertPolicy}{
  const requested=request.calendar_only===true?"none":request.urgency==="high"?"urgent":request.urgency==="low"?"gentle":request.urgency==="no_urgency"?"vibrate":undefined;
  if(request.calendar_only===true&&request.urgency!==undefined)throw new Error("contradictory_delivery");
  if(requested&&request.alert_policy&&request.alert_policy!==requested)throw new Error("contradictory_delivery");
  if(requested&&request.mode&&request.mode!==legacyModeForPolicy(requested))throw new Error("contradictory_delivery");
  if(request.alert_policy&&request.mode&&request.mode!==legacyModeForPolicy(request.alert_policy))throw new Error("contradictory_delivery");
  // Legacy full-replacement clients must echo the lossy compatibility mode.
  // "loud" cannot distinguish gentle from urgent and "silent" cannot
  // distinguish legacy quiet execution from explicit no-alarm. Preserve the
  // canonical policy when that echoed mode has not actually changed.
  const fromMode=request.mode?(current&&request.mode===legacyModeForPolicy(current)?current:policyForLegacyMode(request.mode)):undefined;
  const policy=requested??request.alert_policy??fromMode??current??(request.entity_kind==="event"?"none":"vibrate");
  return {mode:legacyModeForPolicy(policy),alert_policy:policy};
}
