/** Offline, read-only preview of a proposed legacy Calendar import. Emits counts only. */
import {readFileSync} from "node:fs";
import {generateOccurrences,parseDate,type SeriesSpec} from "../src/recurrence.ts";

type OneTime={kind:"one_time";source_id:string;label:string;mode:"loud"|"vibrate"|"silent";timezone:string;fire_at:string};
type Series={kind:"series";source_id:string;label:string;mode:"loud"|"vibrate"|"silent";timezone:string;time_local:string;start_date:string;recurrence:SeriesSpec["recurrence"];exceptions?:Array<{local_date:string;kind:"skip"}>};
type Input={version:1;items:Array<OneTime|Series>};

function main(){
  const [path,from,to]=process.argv.slice(2);
  if(!path||!from||!to)throw new Error("usage: migration-dry-run.ts <fixture.json> <from-date> <through-date>");
  const first=parseDate(from),last=parseDate(to);
  if(last<first||last-first>366*86_400_000)throw new Error("invalid_generation_window");
  const input=JSON.parse(readFileSync(path,"utf8")) as Input;
  if(input.version!==1||!Array.isArray(input.items)||input.items.length>10_000)throw new Error("invalid_migration_input");
  const seen=new Set<string>();
  const counts={proposed_one_time:0,proposed_series:0,generated_occurrences:0,skipped_occurrences:0};
  for(const item of input.items){
    if(!item.source_id||seen.has(item.source_id))throw new Error("invalid_source_identity");
    seen.add(item.source_id);
    if(item.kind==="one_time"){
      const epoch=Date.parse(item.fire_at);
      if(!Number.isFinite(epoch))throw new Error("invalid_fire_at");
      counts.proposed_one_time++;
      if(epoch>=first&&epoch<last+86_400_000)counts.generated_occurrences++;
    }else if(item.kind==="series"){
      counts.proposed_series++;
      const spec:SeriesSpec={label:item.label,mode:item.mode,time_local:item.time_local,timezone:item.timezone,start_date:item.start_date,recurrence:item.recurrence};
      const occurrences=generateOccurrences(spec,from,to);
      counts.generated_occurrences+=occurrences.length;
      const dates=new Set(occurrences.map(row=>row.local_date));
      for(const exception of item.exceptions??[]){
        if(exception.kind!=="skip"||!dates.has(exception.local_date))throw new Error("invalid_exception");
        dates.delete(exception.local_date);counts.skipped_occurrences++;
      }
    }else throw new Error("invalid_migration_item");
  }
  process.stdout.write(JSON.stringify({counts,production_writes:0})+"\n");
}
main();
