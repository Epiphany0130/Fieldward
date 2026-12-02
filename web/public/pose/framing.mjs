// Use only the image plane. Normalized x and y have different pixel scales.
export function classifyFraming(poses,width,height) {
  if (poses?.length!==1 || !(width>0 && height>0)) return 'UNASSESSED'
  const [head,left,right]=[0,11,12].map(index=>poses[0]?.[index])
  const reliable=p=>p && p.visibility>=0.75 && Number.isFinite(p.x) && Number.isFinite(p.y)
    && p.x>=0 && p.x<=1 && p.y>=0 && p.y<=1
  if (![head,left,right].every(reliable) || Math.abs(left.x-right.x)<0.10) return 'UNASSESSED'
  if ([left,right].some(p=>p.x<0.06 || p.x>0.94 || p.y<0.06 || p.y>0.94)) return 'EDGE'
  const angle=Math.atan2(Math.abs(left.y-right.y)*height,Math.abs(left.x-right.x)*width)
  return angle>Math.PI/12 ? 'TILTED' : 'FRAMED'
}
