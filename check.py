import uuid,urllib.request as req, urllib.parse, http.cookiejar
url="http://127.0.0.1:8080/api"
s=req.build_opener(req.HTTPCookieProcessor(http.cookiejar.CookieJar()))
def call(op,status=200,**data):
 try:r=s.open(req.Request(url,urllib.parse.urlencode(dict(op=op,**data)).encode(),{"X-Tax":"1"}))
 except req.HTTPError as ex:r=ex
 text=r.read().decode()
 assert r.code==status,(r.code,text[:150])
 print('OK',op,data.get('table',''),status)
 if status==200:return __import__("json").loads(text)
def login(name):return call('login',login=name,password='Demo2026!')
call('read',403)
call('login',400,login='admin',password='wrongpass')
login('guest')
call('delete',403,table='charges',id=1)
login('buh')
call('role',403,id=3,role='Бухгалтер')
call('save',table='firms',name='Тест',code='ORG-8888')
def last(t):return call('read')[t][-1]['id']
f=last('firms')
call('save',table='firms',name='Тест 2',code='ORG-8888',id=f)
c=dict(table='charges',firm=f,tax='УСН',period='2026-Q3',due='2026-10-28',amount='100.01')
call('save',**c)
cid=last('charges')
call('save',409,**c)
call('save',400,**(c|dict(amount='-1')))
call('save',**(c|dict(amount='101.01',id=cid)))
p=dict(table='payments',charge=cid,paid_on='2026-10-27',receipt='TEST',amount='99.01')
call('save',**p)
pid=last('payments')
call('save',400,**(p|dict(amount='3',receipt='TEST2')))
assert call('read')['charges'][-1]['balance']==2
call('save',**(p|dict(amount='101.01',id=pid)))
assert call('read')['charges'][-1]['balance']==0
call('delete',409,table='charges',id=cid)
for t,i in [('payments',pid),('charges',cid),('firms',f)]:call('delete',table=t,id=i)
login('admin')
call('role',403,id=1,role='Читатель')
call('role',id=3,role='Бухгалтер')
assert call('read')['users'][2]['role']=='Бухгалтер'
call('role',id=3,role='Читатель')
call('logout')
call('read',403)
assert call('register',login='user'+uuid.uuid4().hex[:6],password='TestDemo9')['me']['role']=='Читатель'
print('OK balances 2.00 → 0.00, rollback, roles, registration')
