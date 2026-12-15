const e={"&":"&amp;","<":"&lt;",">":"&gt;",'"':"&quot;","'":"&#39;"};function t(n){return n==null?"":String(n).replace(/[&<>"']/g,r=>e[r])}export{t as e};
