"""Run from the private pilot directory on the host. No external accounts."""
import ipaddress, json, os, secrets, subprocess, sys, time, uuid
from pathlib import Path
from urllib.request import Request, build_opener, HTTPRedirectHandler, ProxyHandler
from urllib.error import HTTPError
import jwt

env = dict(row.split('=',1) for row in Path('.env').read_text().splitlines() if '=' in row)
def uid():
    return str(uuid.uuid4())

class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, *args):
        return None

http = build_opener(ProxyHandler({}),NoRedirect())
base = 'https://' + env['PILOT_HOST'] if '--https' in sys.argv else 'http://127.0.0.1:49730'
ip = subprocess.check_output(['docker','inspect','ouvira-pilot-auth-1','--format','{{range .NetworkSettings.Networks}}{{.IPAddress}}{{end}}'],text=True).strip()
assert ipaddress.ip_address(ip).is_private
admin = 'http://' + ip + ':9999/admin/users'
def request(path, body=None, token=None, expect=(200,), method=None):
    private = path.startswith('/admin/users')
    url = admin + path[len('/admin/users'):] if private else base+path
    headers = {'Content-Type':'application/json'}
    if not private:
        headers['apikey']=env['PUBLIC_KEY']
    else:
        token=jwt.encode({'role':'service_role','aud':'authenticated','exp':int(time.time())+45},env['JWT_SECRET'],algorithm='HS256')
    if token:
        headers['Authorization']='Bearer '+token
    req=Request(url,data=None if body is None else json.dumps(body).encode(),headers=headers,method=method)
    try:
        res=http.open(req,timeout=10)
    except HTTPError as e:
        res=e
    with res:
        if res.status not in expect:
            raise RuntimeError(path.split('?')[0]+' HTTP '+str(res.status))
        return json.load(res) if res.status==200 else None

def make_account():
    cred={'email':'pilot-'+secrets.token_hex(7)+'@ouvira.invalid','password':secrets.token_urlsafe(23)}
    user=request('/admin/users',{**cred,'email_confirm':True})
    return str(uuid.UUID(user['id'])),cred

def login(cred):
    return request('/auth/v1/token?grant_type=password',cred)

def test():
    opts=request('/auth/v1/settings')
    assert opts['disable_signup'] and opts['external']['email']
    request('/auth/v1/signup',{},expect=(404,))
    request('/auth/v1/admin/users',expect=(404,))
    request('/rest/v1/rpc/ouvira_profiles',{},expect=(401,403))
    print('private routes OK')
    created=[]
    group=None
    try:
        for _ in range(2):
            created.append(make_account())
        phone=login(created[0][1])
        pc=login(created[0][1])
        guest=login(created[1][1])
        phone=request('/auth/v1/token?grant_type=refresh_token',{'refresh_token':phone['refresh_token']})
        assert request('/auth/v1/user',token=phone['access_token'])['id']==created[0][0]
        def rpc(who,name,params,code=200):
            return request('/rest/v1/rpc/ouvira_'+name,params,who['access_token'],(code,))
        def register(who,label,profile=None):
            dev=uid()
            data=rpc(who,'register',dict(p_name='Piloto',p_profile=profile,p_device=dev,p_label=label))
            return dict(p_device=dev,p_profile=data['profile']['id'])
        a=register(phone,'Android')
        b=register(pc,'Web',a['p_profile'])
        c=register(guest,'Convidado')
        rpc(guest,'org_list',a,403)
        print('accounts, token refresh and isolation OK')
        items=[dict(id=uid(),title=t,artist='Teste',album='Disco',durationMs=122000) for t in ['A','B','A']]
        queue=dict(kind='queue',name='Viagem',items=items,current=1,positionMs=3000,shuffle=False,repeat=0)
        rpc(phone,'push',dict(a,p_op=uid(),p_id=uid(),p_base=0,p_body=queue,p_deleted=False))
        assert rpc(pc,'pull',dict(b,p_after=0))['documents'][0]['body']==queue
        body=dict(items=[{k:v for k,v in items[0].items() if k!='id'}])
        rpc(phone,'collection_push',dict(a,p_kind='favorites',p_body=body,p_op=uid(),p_base=0))
        assert rpc(pc,'collection_pull',dict(b,p_kind='favorites'))['body']==body
        group=rpc(phone,'org_create',dict(a,p_name='Equipe'))['id']
        code=rpc(phone,'org_invite',dict(a,p_group=group,p_role='MEMBER'))['code']
        assert rpc(guest,'org_accept',dict(c,p_code=code))['id']==group
        share=dict(p_group=group,p_id=uid())
        doc={'items':[{k:v for k,v in t.items() if k!='id'} for t in items]}
        rpc(phone,'share_publish',dict(a,**share,p_name='Viagem',p_body=doc))
        assert rpc(guest,'share_get',dict(c,**share))['body']==doc
        rpc(guest,'share_remove',dict(c,**share),403)
        rpc(phone,'share_remove',dict(a,**share))
        rpc(guest,'share_get',dict(c,**share),403)
        print('queue A-B-A, collection and group OK')
        room=rpc(phone,'event_create',dict(a,p_name='Teste'))
        event=room['event']['id']
        rpc(guest,'event_join',dict(c,p_code=room['invite']['code']))
        item=uid()
        rpc(guest,'event_request',dict(c,p_event=event,p_item=item,p_title='Faixa',p_artist='Grupo',p_album='Disco',p_duration_ms=121000))
        rpc(phone,'event_vote',dict(a,p_event=event,p_item=item,p_seq=1,p_up=True))
        rpc(phone,'event_end',dict(a,p_event=event))
        print('event, request and voting OK')
        rpc(pc,'connect_presence',dict(b,p_enabled=True,p_platform='web'))
        cmd=uid()
        send=dict(a,p_command=cmd,p_target=b['p_device'],p_type='next',p_payload={},p_ttl_sec=15)
        rpc(phone,'connect_send',send)
        assert rpc(phone,'connect_send',send)['deduplicated']
        assert [x['id'] for x in rpc(pc,'connect_poll',b)['commands']]==[cmd]
        rpc(pc,'connect_ack',dict(b,p_command=cmd,p_status='executed'))
        assert not rpc(pc,'connect_poll',b)['commands']
        rpc(phone,'revoke',b)
        rpc(pc,'connect_devices',b,403)
        rpc(phone,'org_delete',dict(a,p_group=group))
        group=None
        request('/auth/v1/logout',{},phone['access_token'],(200,204))
        print('command, confirmation, revocation and logout OK')
    finally:
        if group:
            rpc(phone,'org_delete',dict(a,p_group=group))
        for user,_ in reversed(created):
            request('/admin/users/'+user,expect=(200,204),method='DELETE')
        print('temporary accounts removed',len(created))

if __name__=='__main__':
    if not __debug__: raise SystemExit('Run without -O')
    test()
