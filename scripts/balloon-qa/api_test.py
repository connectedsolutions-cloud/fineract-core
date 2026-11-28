import os, urllib.request, urllib.error, json,base64,pathlib,datetime
base=pathlib.Path(os.environ['BALLOON_QA_DIR']);state=json.loads((base/'runtime-state.json').read_text());url=f"http://127.0.0.1:{state['port']}/fineract-provider/api/v1"
user='mifos';password='password'
def api(path,body=None,method=None,actor=None):
 auth=base64.b64encode(((actor or user)+':'+('TestBalon7!Ab' if actor else password)).encode()).decode()
 req=urllib.request.Request(url+path,data=None if body is None else json.dumps(body).encode(),headers={'Authorization':'Basic '+auth,'Fineract-Platform-TenantId':'balloon_test','Content-Type':'application/json'},method=method or ('GET' if body is None else 'POST'))
 try:
  with urllib.request.urlopen(req,timeout=60) as r:return json.load(r)
 except urllib.error.HTTPError as e:
  value=e.read().decode(); print(path,e.code,value[:2500]);raise
if __name__=='__main__':
 for p in ['/offices','/businessdate','/loanproducts/template','/delinquency/buckets']:
  d=api(p);(base/('seed-'+p.strip('/').replace('/','-')+'.json')).write_text(json.dumps(d,indent=2));print(p, str(d)[:500])
