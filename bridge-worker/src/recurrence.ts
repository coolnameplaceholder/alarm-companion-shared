import type { AlertPolicy, EntityKind, Mode } from "./ledger.ts";
import {validPriorityInput} from "./priority.ts";

export type Recurrence =
  | { kind: "daily" }
  | { kind: "weekdays" }
  | { kind: "weekly"; weekdays: number[] }
  | { kind: "every_n_weeks"; interval: number; weekdays: number[] }
  | { kind: "monthly"; day_of_month: number }
  | { kind: "every_n_months"; interval: number; day_of_month: number }
  | { kind: "yearly"; month: number; day_of_month: number };

export interface SeriesSpec {
  label: string;
  mode: Mode;
  alert_policy?: AlertPolicy;
  entity_kind?: EntityKind;
  duration_minutes?: number;
  all_day?: boolean;
  notes?: string | null;
  note_title?: string | null;
  notes_preview?: "body" | "title";
  location?: string | null;
  priority_level?: number;
  time_local: string;
  timezone: string;
  start_date: string;
  end_date?: string | null;
  recurrence: Recurrence;
}

export interface GeneratedOccurrence {
  local_date: string;
  scheduled_local_datetime: string;
  fire_at: string;
  fire_at_epoch_ms: number;
}

const DAY_MS = 86_400_000;
const DATE_RE = /^\d{4}-\d{2}-\d{2}$/;
const TIME_RE = /^([01]\d|2[0-3]):([0-5]\d)$/;

export function parseDate(value: string): number {
  if (!DATE_RE.test(value)) throw new Error("invalid_date");
  const epoch = Date.parse(`${value}T00:00:00.000Z`);
  if (!Number.isFinite(epoch) || new Date(epoch).toISOString().slice(0, 10) !== value) throw new Error("invalid_date");
  return epoch;
}

export function dateAt(epoch: number, timezone: string): string {
  const p = wallParts(epoch, timezone);
  return `${p.year}-${two(p.month)}-${two(p.day)}`;
}

export function addDays(date: string, days: number): string {
  return new Date(parseDate(date) + days * DAY_MS).toISOString().slice(0, 10);
}

export function validateSeries(spec: SeriesSpec): string | null {
  if (!spec.label?.trim() || spec.label.length > 200) return "invalid_label";
  if (!["loud", "vibrate", "silent"].includes(spec.mode)) return "invalid_mode";
  if (spec.alert_policy && !["none","vibrate","gentle","urgent","legacy_silent"].includes(spec.alert_policy)) return "invalid_alert_policy";
  if (spec.entity_kind && !["event","reminder"].includes(spec.entity_kind)) return "invalid_entity_kind";
  if (spec.duration_minutes!==undefined&&(!Number.isInteger(spec.duration_minutes)||spec.duration_minutes<0||spec.duration_minutes>10080)) return "invalid_duration_minutes";
  if (spec.entity_kind==="event"&&(spec.duration_minutes??0)<1) return "event_requires_duration";
  if ((spec.notes?.length??0)>2000) return "invalid_notes";
  if ((spec.note_title?.length??0)>200) return "invalid_note_title";
  if (spec.notes_preview!==undefined&&spec.notes_preview!=="body"&&spec.notes_preview!=="title") return "invalid_notes_preview";
  if ((spec.location?.length??0)>300) return "invalid_location";
  if (!validPriorityInput(spec.priority_level)) return "invalid_priority_level";
  if (!TIME_RE.test(spec.time_local)) return "invalid_local_time";
  if (!spec.timezone || spec.timezone.length > 64) return "invalid_timezone";
  try { new Intl.DateTimeFormat("en-GB", { timeZone: spec.timezone }).format(0); }
  catch { return "invalid_timezone"; }
  try { parseDate(spec.start_date); if (spec.end_date) parseDate(spec.end_date); }
  catch { return "invalid_date"; }
  if (spec.end_date && spec.end_date < spec.start_date) return "end_before_start";
  const r = spec.recurrence;
  if (!r || !["daily", "weekdays", "weekly", "every_n_weeks", "monthly", "every_n_months", "yearly"].includes(r.kind)) return "invalid_recurrence";
  if (r.kind === "weekly" || r.kind === "every_n_weeks") {
    if (!Array.isArray(r.weekdays) || r.weekdays.length < 1 || r.weekdays.length > 7 ||
      new Set(r.weekdays).size !== r.weekdays.length ||
      r.weekdays.some(d => !Number.isInteger(d) || d < 1 || d > 7)) return "invalid_weekdays";
  }
  if (r.kind === "monthly" || r.kind === "every_n_months" || r.kind === "yearly") {
    if (!Number.isInteger(r.day_of_month) || r.day_of_month < 1 || r.day_of_month > 31) return "invalid_day_of_month";
  }
  if (r.kind === "yearly" && (!Number.isInteger(r.month) || r.month < 1 || r.month > 12)) return "invalid_month";
  if (r.kind === "every_n_weeks" || r.kind === "every_n_months") {
    if (!Number.isInteger(r.interval) || r.interval < 1 || r.interval > 52) return "invalid_interval";
  }
  return null;
}

export function matchesRecurrence(date: string, spec: SeriesSpec): boolean {
  if (date < spec.start_date || (spec.end_date && date > spec.end_date)) return false;
  const epoch = parseDate(date);
  const start = parseDate(spec.start_date);
  const weekday = (new Date(epoch).getUTCDay() + 6) % 7 + 1; // ISO Monday=1
  const r = spec.recurrence;
  switch (r.kind) {
    case "daily": return true;
    case "weekdays": return weekday <= 5;
    case "weekly": return r.weekdays.includes(weekday);
    case "every_n_weeks": {
      const startMonday = start - (((new Date(start).getUTCDay() + 6) % 7) * DAY_MS);
      const weekIndex = Math.floor((epoch - startMonday) / (7 * DAY_MS));
      return weekIndex % r.interval === 0 && r.weekdays.includes(weekday);
    }
    case "monthly": return new Date(epoch).getUTCDate() === r.day_of_month;
    case "every_n_months": {
      const d = new Date(epoch); const s = new Date(start);
      const monthIndex = (d.getUTCFullYear() - s.getUTCFullYear()) * 12 + d.getUTCMonth() - s.getUTCMonth();
      return monthIndex % r.interval === 0 && d.getUTCDate() === r.day_of_month;
    }
    case "yearly": {
      const d = new Date(epoch);
      return d.getUTCMonth() + 1 === r.month && d.getUTCDate() === r.day_of_month;
    }
  }
}

export function occurrenceForDate(date: string, spec: SeriesSpec): GeneratedOccurrence | null {
  if (!matchesRecurrence(date, spec)) return null;
  const epoch = resolveLocalTime(date, spec.time_local, spec.timezone);
  return {
    local_date: date,
    scheduled_local_datetime: `${date}T${spec.time_local}`,
    fire_at: new Date(epoch).toISOString(),
    fire_at_epoch_ms: epoch,
  };
}

export function generateOccurrences(spec: SeriesSpec, fromDate: string, throughDate: string): GeneratedOccurrence[] {
  const problem = validateSeries(spec);
  if (problem) throw new Error(problem);
  const start = parseDate(fromDate); const end = parseDate(throughDate);
  if (end < start || end - start > 366 * DAY_MS) throw new Error("invalid_generation_window");
  const out: GeneratedOccurrence[] = [];
  for (let day = start; day <= end; day += DAY_MS) {
    const item = occurrenceForDate(new Date(day).toISOString().slice(0, 10), spec);
    if (item) out.push(item);
  }
  return out;
}

export async function occurrenceId(seriesId: string, localDate: string): Promise<string> {
  const raw = new TextEncoder().encode(`alarm-companion-occurrence-v1:${seriesId}:${localDate}`);
  const digest = new Uint8Array(await crypto.subtle.digest("SHA-256", raw));
  const id = digest.slice(0, 16);
  id[6] = (id[6]! & 0x0f) | 0x50;
  id[8] = (id[8]! & 0x3f) | 0x80;
  const hex = Array.from(id, b => b.toString(16).padStart(2, "0")).join("");
  return `${hex.slice(0,8)}-${hex.slice(8,12)}-${hex.slice(12,16)}-${hex.slice(16,20)}-${hex.slice(20)}`;
}

export function recurrenceSummary(r: Recurrence): string {
  switch (r.kind) {
    case "daily": return "Daily";
    case "weekdays": return "Weekdays";
    case "weekly": return `Weekly on ${r.weekdays.join(",")}`;
    case "every_n_weeks": return `Every ${r.interval} weeks on ${r.weekdays.join(",")}`;
    case "monthly": return `Monthly on day ${r.day_of_month}`;
    case "every_n_months": return `Every ${r.interval} months on day ${r.day_of_month}`;
    case "yearly": return `Yearly on ${r.month}/${r.day_of_month}`;
  }
}

interface Parts { year: string; month: number; day: number; hour: number; minute: number }
function two(n: number): string { return String(n).padStart(2, "0"); }
function wallParts(epoch: number, timezone: string): Parts {
  const values = new Intl.DateTimeFormat("en-GB", {
    timeZone: timezone, year: "numeric", month: "2-digit", day: "2-digit",
    hour: "2-digit", minute: "2-digit", hourCycle: "h23",
  }).formatToParts(epoch);
  const parts = Object.fromEntries(values.map(p => [p.type, p.value]));
  return {year: parts.year!, month: Number(parts.month), day: Number(parts.day), hour: Number(parts.hour), minute: Number(parts.minute)};
}

/** Fall-back folds choose the earlier instant; spring gaps shift forward by the gap. */
export function resolveLocalTime(date: string, time: string, timezone: string): number {
  const day = parseDate(date);
  const match = TIME_RE.exec(time);
  if (!match) throw new Error("invalid_local_time");
  const hour = Number(match[1]); const minute = Number(match[2]);
  const naive = day + (hour * 60 + minute) * 60_000;
  const target = `${date}T${time}`;
  const candidates = new Set<number>();
  for (const hours of [-36, -12, 0, 12, 36]) {
    const probe = naive + hours * 3_600_000;
    const p = wallParts(probe, timezone);
    const wallAsUtc = Date.UTC(Number(p.year), p.month - 1, p.day, p.hour, p.minute);
    const offset = wallAsUtc - Math.floor(probe / 60_000) * 60_000;
    candidates.add(naive - offset);
  }
  const ranked = [...candidates].map(epoch => {
    const p = wallParts(epoch, timezone);
    return {epoch, wall: `${p.year}-${two(p.month)}-${two(p.day)}T${two(p.hour)}:${two(p.minute)}`};
  });
  const exact = ranked.filter(c => c.wall === target).sort((a,b) => a.epoch - b.epoch);
  if (exact.length) return exact[0]!.epoch;
  const shifted = ranked.filter(c => c.wall > target).sort((a,b) => a.wall.localeCompare(b.wall) || a.epoch - b.epoch);
  if (shifted.length && shifted[0]!.wall.slice(0,10) === date) return shifted[0]!.epoch;
  throw new Error("unresolvable_local_time");
}
