#!/usr/bin/env python3
"""Measure an explicitly reserved provider allocation using synthetic input only."""
from __future__ import annotations

import argparse
from collections import Counter, deque
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
from decimal import Decimal, InvalidOperation
import hashlib
import http.client
import json
import os
from pathlib import Path
import re
import sqlite3
import sys
import time
from threading import Event, Lock
from urllib.parse import urlencode
from uuid import uuid4

KIE = 'kie.ai'
ACE = 'acemusic.ai'
TEXT = {'dola', 'gpt'}
HOST = {KIE: 'api.kie.ai', ACE: 'api.acemusic.ai', 'dola': 'ark.ap-southeast.bytepluses.com', 'gpt': 'api.openai.com'}
MODELS = {KIE: {'V6'}, ACE: {'acemusic1.0'}, 'dola': {'seed-2-0-pro-260328'}, 'gpt': {'gpt-6.1-sol', 'gpt-6.2-sol'}}
SMALL = {KIE: (30, 10, 10_000_000), ACE: (10, 5, 10_000_000), 'dola': (500, 50, 5_000_000), 'gpt': (500, 50, 10_000_000)}
LYRICS = 'Morning light across the bay\nA quiet song begins today\nClouds are drifting out to sea\nBring the morning home to me'
PROMPT = 'Write four short, original lines for a pop song about sunrise at sea. Return only the lyrics.'
TEXT_INPUT_BOUND = 512  # Synthetic ASCII input and protocol framing for the exact payload below.
UTC = timezone.utc


class Stop(ValueError):
    """The remaining capacity or the provider response cannot be accepted."""


def integer(row, name, lo=0, hi=2**40):
    value = row[name]
    if type(value) is not int or not lo <= value <= hi:
        raise Stop(f'Invalid integer {name}')
    return value


def token_cost(tokens, rate):
    return (tokens * rate + 999_999) // 1_000_000


def verified_ref(value):
    return isinstance(value, str) and 1 <= len(value) <= 200 and not any(c.isspace() for c in value) and not value.startswith('CONFIRM-')


def read_plan(cfg, live):
    mode = cfg['mode']
    if mode not in {'bounded', 'full'}:
        raise Stop('Unknown run mode')
    totals = integer(cfg, 'total_calls', 1), integer(cfg, 'budget_microusd', 1)
    if mode == 'bounded' and (totals[0] > 1100 or totals[1] > 55_000_000):
        raise Stop('Bounded run exceeds the aggregate authorization')
    end = None
    if live:
        if not verified_ref(cfg['approval_ref']) or cfg['quota_isolation'] != 'reserved-test':
            raise Stop('Verified authorization and test capacity reservation required')
        start, end = [datetime.strptime(cfg[key], '%Y-%m-%dT%H:%M:%SZ').replace(tzinfo=UTC) for key in ('start_utc', 'end_utc')]
        if not start <= datetime.now(UTC) < end or not 0 < (end-start).total_seconds() <= 8*3600:
            raise Stop('Outside the approved UTC window')
    counts, unique, scope_ids = Counter(), set(), set()
    planned, reserve = 0, 0
    for row in cfg['scopes']:
        provider = row['provider']
        tag = row['label']
        if provider not in HOST or not re.fullmatch(r'[a-z0-9-]{1,20}', tag) or tag in unique:
            raise Stop('Unknown provider or duplicate label')
        counts[provider] += 1
        unique.add(tag)
        if counts[provider] > (3 if provider == KIE else 1) or row['model'] not in MODELS[provider]:
            raise Stop(f'{tag}: invalid scope count or model')
        if live and (not all(verified_ref(row[key]) for key in ('account_id','scope_proof','pricing_proof','capacity_reservation'))
                     or (provider, row['account_id']) in scope_ids):
            raise Stop(f'{tag}: verified distinct account, billing and reserved allocation required')
        scope_ids.add((provider, row['account_id']))
        if not re.fullmatch(r'QF_VENDOR_[A-Z0-9_]{1,48}', row['key_env']):
            raise Stop(f'{tag}: supply a test credential environment reference')
        calls = integer(row, 'calls', 1)
        budget = integer(row, 'budget_microusd', 1)
        concurrency = integer(row, 'concurrency', 1, 100)
        submissions = integer(row, 'submissions', concurrency, calls)
        if mode == 'bounded' and any(a>b for a,b in zip((calls,concurrency,budget),SMALL[provider])):
            raise Stop(f'{tag}: exceeds bounded authorization')
        if provider == ACE and concurrency > 5:
            raise Stop('ACE exceeds 5 in flight')
        if provider == 'gpt' and live and not re.fullmatch(r'proj_[A-Za-z0-9_-]+', row['account_id']):
            raise Stop('GPT requires the approved OpenAI project ID')
        if provider in TEXT:
            rpm = integer(row, 'rpm', 1)
            tpm = integer(row, 'tpm', 1)
            if rpm > (30000 if provider=='dola' else 5000) or tpm > (1500000 if provider=='dola' else 1000000):
                raise Stop(f'{tag}: exceeds the requested RPM or TPM ceiling')
            maximum = integer(row, 'max_output_tokens', 16, 8000)
            if TEXT_INPUT_BOUND + maximum > tpm:
                raise Stop(f'{tag}: one request exceeds its token allocation')
            per_submit = token_cost(TEXT_INPUT_BOUND, integer(row, 'input_microusd_per_million', 1)) + token_cost(maximum, integer(row, 'output_microusd_per_million', 1))
            per_job, polls = per_submit, 0
        else:
            if provider == KIE:
                integer(row, 'creates_per_ten_seconds', 1, 18)
            polls = integer(row, 'polls_per_submission', 1, 200)
            integer(row, 'poll_interval_seconds', 5, 360)
            per_submit = integer(row, 'submit_microusd', 1)
            per_job = per_submit + polls*integer(row, 'poll_microusd')
        attempts = submissions*(1+polls)
        cost = submissions*per_job
        if attempts > calls or cost > budget:
            raise Stop(f'{tag}: insufficient calls or cost reserve for planned polling and submissions')
        row.update(reserve_submit=per_submit, planned_calls=attempts, planned_microusd=cost)
        planned += attempts
        reserve += cost
    if not unique or planned > totals[0] or reserve > totals[1]:
        raise Stop('Aggregate planned requests exceed the authorization')
    if mode=='full' and (counts != {KIE:3, ACE:1, 'dola':1, 'gpt':1} or any(row['concurrency']!=({KIE:100,ACE:5,'dola':50,'gpt':50}[row['provider']]) for row in cfg['scopes'])):
        raise Stop('Full mode requires 100×3 KIE, 5 ACE, and 50×2 lyric slots')
    return end, {'mode': mode, 'planned_calls': planned, 'planned_max_microusd': reserve,
                 'scopes': [{k: row[k] for k in ('label','model','submissions','concurrency','planned_calls','planned_microusd')} for row in cfg['scopes']]}


class Ledger:
    def __init__(self, path, cfg, end):
        fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
        os.close(fd)
        self.db = sqlite3.connect(path, check_same_thread=False)
        self.db.executescript('CREATE TABLE attempts(id INTEGER PRIMARY KEY, scope TEXT, kind TEXT, started TEXT, held INTEGER, code TEXT, latency_ms REAL, observed INTEGER);'
                              'CREATE TABLE jobs(mark TEXT PRIMARY KEY, scope TEXT, receipt TEXT, outcome TEXT, elapsed_ms REAL);')
        self.cfg, self.end, self.lock, self.halt = cfg, end, Lock(), Event()
        self.active, self.peak = Counter(), Counter()

    def reserve(self, row, kind, held):
        with self.lock, self.db:
            now = datetime.now(UTC)
            if now >= self.end or (kind == 'submit' and self.halt.is_set()):
                raise Stop('New calls stopped')
            at_limit = False
            for scope, calls, budget in ((None, self.cfg['total_calls'], self.cfg['budget_microusd']),
                                          (row['label'], row['calls'], row['budget_microusd'])):
                used, amount = self.db.execute('SELECT COUNT(*), COALESCE(SUM(held),0) FROM attempts WHERE ? IS NULL OR scope=?', (scope,scope)).fetchone()
                if used >= calls or amount+held > budget:
                    self.halt.set()
                    raise Stop('Approved limit reached')
                at_limit |= used+1 == calls or amount+held == budget
            if at_limit:
                self.halt.set()
            return self.db.execute('INSERT INTO attempts(scope,kind,started,held) VALUES (?,?,?,?)', (row['label'],kind,now.isoformat(),held)).lastrowid

    def finish(self, ident, code, start, observed=None):
        with self.lock, self.db:
            self.db.execute('UPDATE attempts SET code=?,latency_ms=?,observed=? WHERE id=?', (code,(time.monotonic()-start)*1000,observed,ident))

    def job(self, mark, label, receipt, outcome, elapsed):
        with self.lock, self.db:
            self.db.execute('INSERT OR REPLACE INTO jobs VALUES (?,?,?,?,?)', (mark,label,receipt,outcome,elapsed*1000))

    def capacity(self, label, delta):
        with self.lock:
            self.active[label] += delta
            self.peak[label] = max(self.peak[label], self.active[label])

    def report(self):
        result = {}
        for row in self.cfg['scopes']:
            label = row['label']
            calls, held, billed = self.db.execute('SELECT COUNT(*),COALESCE(SUM(held),0),COALESCE(SUM(observed),0) FROM attempts WHERE scope=?', (label,)).fetchone()
            codes = dict(self.db.execute('SELECT COALESCE(code,\'unknown\'), COUNT(*) FROM attempts WHERE scope=? GROUP BY code',(label,)))
            jobs = dict(self.db.execute('SELECT outcome,COUNT(*) FROM jobs WHERE scope=? GROUP BY outcome',(label,)))
            timing = {}
            for name,query in (('submit','SELECT latency_ms FROM attempts WHERE scope=? AND kind=\'submit\' AND latency_ms IS NOT NULL'),
                               ('terminal','SELECT elapsed_ms FROM jobs WHERE scope=? AND outcome IN (\'succeeded\',\'failed\')')):
                samples=sorted(x[0] for x in self.db.execute(query,(label,)))
                if samples:
                    timing[name]={f'p{p}_ms':round(samples[(len(samples)*p+99)//100-1],2) for p in (50,95,99)}
            result[label]={'calls':calls, 'held_upper_microusd':held, 'observed_partial_microusd':billed, 'outcomes':jobs,
                           'peak_outstanding':self.peak[label], 'codes':codes, 'timing':timing}
        return result


class Limiter:
    def __init__(self, interval, requests, tokens=0):
        self.interval, self.requests, self.tokens = interval, requests, tokens
        self.log, self.used, self.lock = deque(), 0, Lock()

    def wait(self, end, weight=0, halt=None):
        while datetime.now(UTC) < end and not (halt and halt.is_set()):
            with self.lock:
                now = time.monotonic()
                while self.log and self.log[0][0]+self.interval <= now:
                    self.used -= self.log.popleft()[1]
                if len(self.log)<self.requests and (not self.tokens or self.used+weight<=self.tokens):
                    self.used += weight
                    self.log.append((now,weight))
                    return
            time.sleep(.05)
        raise Stop('Rate wait reached stop or window boundary')


def request(ledger, row, key, kind, path, data=None, extra=None):
    held = row['reserve_submit'] if kind=='submit' else row['poll_microusd']
    ident = ledger.reserve(row, kind, held)
    provider = row['provider']
    timeout = max(.05, min(120, (ledger.end-datetime.now(UTC)).total_seconds()))
    conn = http.client.HTTPSConnection(HOST[provider],timeout=timeout)
    start = time.monotonic()
    code = 'unknown'
    observed = None
    try:
        headers = {'Authorization':'Bearer '+key,'Content-Type':'application/json',**(extra or {})}
        conn.request('POST' if data is not None else 'GET',path,body=json.dumps(data) if data is not None else None,headers=headers)
        reply = conn.getresponse()
        code = str(reply.status)
        if reply.status != (202 if provider==ACE and kind=='submit' else 200):
            raise Stop('Provider rejected or did not acknowledge the request')
        raw = reply.read(2_097_153)
        if len(raw)>2_097_152:
            raise Stop('Provider response exceeded the receipt limit')
        result = json.loads(raw)
        if not isinstance(result,dict):
            raise Stop('Invalid provider response')
        if provider==KIE and result.get('code')!=200:
            code = 'kie-'+str(result['code']) if type(result.get('code')) is int else 'kie-invalid'
            raise Stop('KIE did not acknowledge the request')
        if provider in TEXT:
            usage = result['usage']
            i, o = ('input_tokens','output_tokens') if provider=='gpt' else ('prompt_tokens','completion_tokens')
            observed = token_cost(integer(usage,i,0,TEXT_INPUT_BOUND),row['input_microusd_per_million']) + token_cost(integer(usage,o,0,row['max_output_tokens']),row['output_microusd_per_million'])
        if provider==ACE:
            try:
                price = Decimal(str(result.get('price_usd','NaN'))) * 1_000_000
            except InvalidOperation:
                price = Decimal('NaN')
            if not price.is_finite() or not 0<=price<=row['reserve_submit'] or price!=price.to_integral_value():
                # An accepted task remains recoverable by its private receipt.
                ledger.halt.set()
                code = 'ace-price-unconfirmed'
        return result, (int(price) if provider==ACE and code!='ace-price-unconfirmed' else None), ident
    finally:
        conn.close()
        ledger.finish(ident,code,start,observed)


def exercise(ledger, row, key, mark, start_gate, submit_limit, poll_limit):
    provider, label = row['provider'], row['label']
    start_gate.wait()
    started = time.monotonic()
    receipt, outcome, occupied = None, 'not_started', False
    try:
        if provider in TEXT:
            model = row['model']
            endpoint = '/v1/responses' if provider=='gpt' else '/api/v3/chat/completions'
            body = ({'model':model, 'input':PROMPT, 'max_output_tokens':row['max_output_tokens'], 'service_tier':'default', 'store':False}
                    if provider=='gpt' else {'model':model,'messages':[{'role':'user','content':PROMPT}], 'thinking':{'type':'disabled'}, 'max_tokens':row['max_output_tokens']})
            submit_limit.wait(ledger.end,TEXT_INPUT_BOUND+row['max_output_tokens'],ledger.halt)
            outcome = 'unconfirmed'
            ledger.capacity(label,1)
            occupied = True
            data,_,_ = request(ledger,row,key,'submit',endpoint,body,{'OpenAI-Project':row['account_id']} if provider=='gpt' else None)
            model_used = str(data.get('model',''))
            if not (model_used==model or (provider=='gpt' and model_used.startswith(model+'-'))):
                raise Stop('Provider model differs from the approved model')
            finished = (data.get('status')=='completed' and bool(data.get('output')) if provider=='gpt' else
                        data['choices'][0].get('finish_reason')=='stop' and bool(data['choices'][0]['message'].get('content')))
            outcome = 'succeeded' if finished else 'incomplete'
            return
        submit_limit.wait(ledger.end,halt=ledger.halt)
        outcome = 'unconfirmed'
        submit_price = None
        if provider==KIE:
            body = {'model':'ai-music-api/generate','input':{'custom_mode':True,'model':'V6','instrumental':False,
                    'title':'Sunrise at Sea', 'style':'Acoustic pop','lyrics':LYRICS}}
            data,_,submit_id = request(ledger,row,key,'submit','/api/v1/jobs/createTask',body)
            receipt = data['data']['taskId']
            if not isinstance(receipt,str) or not re.fullmatch(r'[A-Za-z0-9_-]{1,255}',receipt):
                receipt = None
                raise Stop('Unconfirmed KIE task ID')
            path = '/api/v1/jobs/recordInfo?'+urlencode({'taskId':receipt})
        else:
            body = {'capability':'song_generate','params':{'model':row['model'],'caption':'Acoustic pop','lyrics':LYRICS,'formats':['mp3']}}
            data,submit_price,submit_id = request(ledger,row,key,'submit','/v1/tasks',body,{'Idempotency-Key':mark})
            receipt = data['task_id']
            if not isinstance(receipt,str) or not re.fullmatch(r't_[0-9a-f]{32}',receipt):
                receipt = None
                raise Stop('Unconfirmed ACE task ID')
            path = '/v1/tasks/'+receipt
        ledger.capacity(label,1)
        occupied = True
        outcome = 'pending'
        ledger.job(mark,label,receipt,outcome,time.monotonic()-started)
        for _ in range(row['polls_per_submission']):
            if (ledger.end-datetime.now(UTC)).total_seconds() <= row['poll_interval_seconds']:
                break
            time.sleep(row['poll_interval_seconds'])
            poll_limit.wait(ledger.end)
            data,price,_ = request(ledger,row,key,'poll',path)
            current = data['data'] if provider==KIE else data
            state = current['state' if provider==KIE else 'status']
            if current.get('taskId' if provider==KIE else 'task_id') != receipt:
                raise Stop('Provider returned a different task')
            if state in ({'success','fail'} if provider==KIE else {'succeeded','failed'}):
                outcome = 'succeeded' if state in {'success','succeeded'} else 'failed'
                if provider==ACE and (price is None or submit_price is None or price>submit_price):
                    ledger.halt.set()
                    outcome = 'unconfirmed_price'
                elif price is not None:
                    with ledger.lock, ledger.db:
                        ledger.db.execute('UPDATE attempts SET observed=? WHERE id=?',(price,submit_id))
                return
            if state not in ({'waiting','queuing','generating'} if provider==KIE else {'queued','running'}):
                raise Stop('Unknown task state')
    except (Stop, OSError, TypeError, KeyError, ValueError, ArithmeticError, IndexError, http.client.HTTPException):
        if outcome != 'not_started':
            ledger.halt.set()
    finally:
        if outcome=='pending':
            # The provider still occupies an async slot after the last sampled poll.
            ledger.halt.set()
        elif occupied:
            ledger.capacity(label,-1)
        ledger.job(mark,label,receipt,outcome,time.monotonic()-started)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('manifest', type=Path)
    parser.add_argument('--execute', action='store_true')
    parser.add_argument('--approval-sha256')
    args = parser.parse_args()
    try:
        path = args.manifest.resolve(strict=True)
        raw = path.read_bytes()
        sha = hashlib.sha256(raw).hexdigest()
        if args.execute and sha!=args.approval_sha256:
            raise Stop('An independently approved manifest SHA-256 is required')
        cfg = json.loads(raw)
        end, plan = read_plan(cfg,args.execute)
        print(json.dumps({'manifest_sha256':sha,**plan},indent=2),flush=True)
        if not args.execute:
            return 0
        rows = cfg['scopes']
        keys = [os.environ.get(row['key_env'],'') for row in rows]
        if any(not re.fullmatch(r'[!-~]{8,2048}',key) for key in keys) or len(keys)!=len(set(keys)):
            raise Stop('Each approved scope requires distinct test credential material')
        ledger = Ledger(path.with_suffix(path.suffix+'.sqlite3'),cfg,end)
        gate = Event()
        with ThreadPoolExecutor(max_workers=sum(row['concurrency'] for row in rows)) as pool:
            tasks = []
            # One worker per slot prevents one account from taking another account's slots.
            def slot(row,key,marks,limit,poll_limit):
                for mark in marks:
                    if ledger.halt.is_set() or datetime.now(UTC)>=end:
                        return
                    exercise(ledger,row,key,mark,gate,limit,poll_limit)
            for row,key in zip(rows,keys):
                provider = row['provider']
                limits = Limiter(60,row['rpm'],row['tpm']) if provider in TEXT else (
                    Limiter(10,row['creates_per_ten_seconds']) if provider==KIE else Limiter(1,row['concurrency']))
                poll_limits = Limiter(1,8 if provider==KIE else 5)
                marks = [uuid4().hex for _ in range(row['submissions'])]
                for i in range(row['concurrency']):
                    tasks.append(pool.submit(slot,row,key,marks[i::row['concurrency']],limits,poll_limits))
            gate.set()
            for task in tasks:
                task.result()
        report = ledger.report()
        print(json.dumps({'ended_utc':datetime.now(UTC).isoformat(),'scopes':report},indent=2))
        return 0 if all(report[r['label']]['outcomes']=={'succeeded':r['submissions']} and
                         (cfg['mode']!='full' or report[r['label']]['peak_outstanding']>=r['concurrency']) for r in rows) else 2
    except (Stop, KeyError, TypeError, ValueError, FileExistsError) as error:
        print(f'Capacity preflight stopped: {error if isinstance(error, Stop) else type(error).__name__}',file=sys.stderr)
        return 2


if __name__=='__main__':
    raise SystemExit(main())
