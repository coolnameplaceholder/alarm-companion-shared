/** Accepts the immediately previous client scale while persisting only 1/2. */
export function normalizePriority(value:number|undefined):1|2 {
  return (value??1)>=2?2:1;
}

export function validPriorityInput(value:number|undefined):boolean {
  return value===undefined||(Number.isInteger(value)&&value>=0&&value<=3);
}
