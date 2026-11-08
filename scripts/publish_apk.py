import sys,os,json,base64,subprocess,urllib.request
apk,build=sys.argv[1],int(sys.argv[2]);T=os.environ['H28T']
def api(o):
    r=urllib.request.Request('https://dvaosem.com/h28api.php',json.dumps(o).encode(),{'X-Api-Token':T,'Content-Type':'application/json'})
    return json.load(urllib.request.urlopen(r,timeout=120))
d=open(apk,'rb').read();n=0
for i in range(0,len(d),5000000):
    n+=1;r=api({'action':'write','path':'hl28/apk/part%d'%n,'content_b64':base64.b64encode(d[i:i+5000000]).decode(),'overwrite':True});print('part',n,r.get('ok',r))
key='j%s'%os.urandom(5).hex()
php='''<?php if(($_GET['k']??'')!=='%s'){http_response_code(403);exit;}
$o=fopen(__DIR__.'/highlights28.apk.tmp','wb');for($i=1;$i<=%d;$i++){$p=__DIR__.'/part'.$i;fwrite($o,file_get_contents($p));unlink($p);}fclose($o);
rename(__DIR__.'/highlights28.apk.tmp',__DIR__.'/highlights28.apk');
file_put_contents(__DIR__.'/latest.json',json_encode(['build'=>%d,'url'=>'https://dvaosem.com/hl28/apk/highlights28.apk']));
echo filesize(__DIR__.'/highlights28.apk');'''%(key,n,build)
print(api({'action':'write','path':'hl28/apk/join.php','content':php,'overwrite':True}).get('ok'))
print('size',urllib.request.urlopen('https://dvaosem.com/hl28/apk/join.php?k='+key).read())
print(api({'action':'delete','path':'hl28/apk/join.php'}).get('ok'))
