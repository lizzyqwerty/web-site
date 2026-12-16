import urllib.request as req, urllib.parse, http.cookiejar, json
from threading import Barrier
from concurrent.futures import ThreadPoolExecutor
def client():
    session=req.build_opener(req.HTTPCookieProcessor(http.cookiejar.CookieJar()))
    def call(op,**data):
        request=req.Request('http://127.0.0.1:8080/api',urllib.parse.urlencode(dict(op=op,**data)).encode(),{'X-Tax':'1'})
        try:
            with session.open(request,timeout=15) as r:return json.load(r)
        except req.HTTPError as e:
            if e.code!=400:raise
            return e.read().decode()
    call('login',login='buh',password='Demo2026!')
    return call
clients=[client(),client()]
api=clients[0]
initial=api('read')
assert not any(f['code']=='ORG-9862' for f in initial['firms'])
api('save',table='firms',name='Контроль параллельной записи',code='ORG-9862')
f=next(x['id'] for x in api('read')['firms'] if x['code']=='ORG-9862')
c=dict(table='charges',firm=f,tax='УСН',period='2026-Q4',due='2027-03-28',amount='100')
api('save',**c)
def row():return next(x for x in api('read')['charges'] if x['firm']==f)
cid=row()['id']
barrier=Barrier(2)
def pay(i):
    barrier.wait()
    result=clients[i]('save',table='payments',charge=cid,receipt='PAR-9862-'+str(i),paid_on='2026-12-14',amount='60')
    return (i,200 if result=={} else 400,result)
try:
    with ThreadPoolExecutor(2) as pool:results=list(pool.map(pay,[0,1]))
    print(results)
    print(row())
    assert sorted(r[1] for r in results)==[200,400] and row()['balance']==40
    error=api('save',**(c|dict(id=cid,amount='59.99')))
    print(error,row())
    assert isinstance(error,str) and row()['amount']==100
finally:
    for p in api('read')['payments']:
        if p['charge']==cid:api('delete',table='payments',id=p['id'])
    api('delete',table='charges',id=cid)
    api('delete',table='firms',id=f)
    assert initial==api('read')
    print('Исходные записи восстановлены')
    for call in clients:call('logout')
