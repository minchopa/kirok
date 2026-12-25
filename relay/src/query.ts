/** A page of the issues of the relay, the last changed first. Also what `scripts/check-app.ts` tries. */
export const LIST = `query($owner:String!,$name:String!,$after:String){repository(owner:$owner,name:$name){issues(first:100,after:$after,` +
  `labels:["auto-report"],orderBy:{field:UPDATED_AT,direction:DESC}){nodes{number title updatedAt}pageInfo{hasNextPage endCursor}}}}`;
