#!/usr/bin/env python3
"""Summarize request timelines without treating bind as display completion."""
import argparse
import collections
import json
import pathlib


VIEWER_STEPS = ('viewer.start', 'viewer.decoded', 'viewer.bind', 'viewer.draw', 'viewer.frame_commit')
VIEWER_ENDS = ('failed', 'superseded', 'detached', 'stale', 'post_rejected', 'unavailable')
VIEWER_EVENTS = ('viewer.open', *VIEWER_STEPS, 'viewer.end')
VIEWER_STAGES = ('preview', 'original')
ADMISSION_EVENTS = ('repository.admission_start', 'repository.admission_end',
                    'repository.admission_bypass')
REPOSITORY_SPANS = {'repository.preview', 'repository.sourcePreview', 'raw.inspect',
                    'raw.extract', 'jpeg.source', 'preview.compact', 'bitmap.decode',
                    'cache.trim'}


def viewer_key(event):
    return event['ns'], event['seq']


def viewer_elapsed(start, end):
    return round((end['ns'] - start['ns']) / 1e6, 3) if start and end else None


def viewer_stage(rows, opened, invalid_open, replacement=None):
    by_step = collections.defaultdict(list)
    discarded_commit = False
    for event in rows:
        # A replacement bind invalidates the earlier bitmap even if its end record was lost.
        if (event['event'] == 'viewer.frame_commit' and replacement
                and viewer_key(event) >= viewer_key(replacement)):
            discarded_commit = True
            continue
        by_step[event['event']].append(event)
    invalid = invalid_open or any(len(items) > 1 for items in by_step.values())
    steps = [next(iter(by_step[step]), None) for step in VIEWER_STEPS]
    started, decoded, bound, drawn, committed = steps
    ended = next(iter(by_step['viewer.end']), None)
    superseded = discarded_commit and bound and not committed
    present = [event for event in [opened, *steps, ended] if event is not None]
    invalid |= any(viewer_key(a) >= viewer_key(b) for a, b in zip(present, present[1:]))
    invalid |= bool(replacement and any(event and viewer_key(event) >= viewer_key(replacement)
                                       for event in (bound, drawn)))
    invalid |= bool(committed and ended)
    invalid |= bool(ended and ended.get('reason') not in VIEWER_ENDS)
    invalid |= bool(drawn and type(drawn.get('hardware')) is not bool)
    invalid |= bool(committed and drawn and drawn.get('hardware') is not True)
    dimensions = ('width', 'height', 'allocation_bytes')
    invalid |= bool(decoded and any(type(decoded.get(k)) is not int or decoded[k] <= 0
                                    for k in dimensions))
    complete = bool(opened and not invalid and all(steps))
    status = ('invalid' if invalid else 'committed' if complete else
              ended['reason'] if opened and ended else 'superseded' if superseded else 'missing')
    return dict(status=status,
                start_to_decode_ms=None if invalid else viewer_elapsed(started, decoded),
                open_to_bind_ms=None if invalid else viewer_elapsed(opened, bound),
                open_to_draw_ms=None if invalid else viewer_elapsed(opened, drawn),
                open_to_frame_commit_ms=viewer_elapsed(opened, committed) if complete else None,
                **{k: decoded[k] if decoded and not invalid else None for k in dimensions})


def event_once(rows, name):
    matches = [e for e in rows if e['event'] == name]
    return matches[0] if len(matches) == 1 else None


def complete_spans(groups, conflicted):
    result = []
    for (session, request), rows in groups.items():
        if (session, request) in conflicted or type(request) is not int or request <= 0:
            continue
        names = {e['event'] for e in rows if e['event'].endswith('.start')
                 and not e['event'].startswith('viewer.')}
        first_span = len(result)
        for name in sorted(names):
            started = event_once(rows, name)
            ended = event_once(rows, name[:-6] + '.end')
            if not started or not ended or viewer_key(started) >= viewer_key(ended):
                continue
            parent = started.get('parent')
            pool = started.get('pool')
            span = dict(session=session, request=request, stage=name[:-6],
                        parent=parent if type(parent) is int and parent > 0 else None,
                        pool=pool if pool in ('MainActivity.actions', 'MainActivity.images')
                        and pool == ended.get('pool') else None,
                        start=viewer_key(started), end=viewer_key(ended),
                        ms=viewer_elapsed(started, ended))
            if name == 'task.start':
                queued = event_once(rows, 'task.enqueue')
                span['enqueue_to_start_ms'] = (
                    viewer_elapsed(queued, started)
                    if queued and pool is not None and pool == queued.get('pool')
                    and viewer_key(queued) < viewer_key(started) else None)
            result.append(span)
        waiting = event_once(rows, 'repository.lock_wait')
        acquired = event_once(rows, 'repository.lock_acquired')
        if waiting and acquired and viewer_key(waiting) < viewer_key(acquired):
            owners = [span for span in result[first_span:]
                      if span['stage'] in ('repository.preview', 'repository.sourcePreview')
                      and span['start'] < viewer_key(waiting) < viewer_key(acquired) < span['end']]
            result.append(dict(session=session, request=request, stage='lock',
                               parent=owners[0]['parent'] if len(owners) == 1 else None,
                               start=viewer_key(waiting), end=viewer_key(acquired),
                               ms=viewer_elapsed(waiting, acquired)))
    return result


def viewer_work(rows, all_starts, status, session, spans, attempts, boundaries, conflicted):
    unknown = dict(repository_spans=None, admission=None)
    start = event_once(rows, 'viewer.start')
    terminal = event_once(rows, 'viewer.decoded') or event_once(rows, 'viewer.end')
    if status == 'invalid' or not start or not terminal or viewer_key(start) >= viewer_key(terminal):
        return unknown
    task_id = start.get('parent')
    if type(task_id) is not int or task_id <= 0:
        return unknown
    task = spans.get(task_id)
    if not task or task['stage'] != 'task' or task['pool'] != 'MainActivity.actions':
        return unknown
    lower, terminal_key = viewer_key(start), viewer_key(terminal)
    next_start = min((viewer_key(e) for e in all_starts if viewer_key(e) > lower),
                     default=task['end'])
    upper = min(terminal_key, next_start)
    if not task['start'] < lower < upper < task['end'] or terminal_key >= task['end']:
        return unknown
    if (any(task['start'] < boundary < task['end'] for boundary in boundaries)
            or ('dropped' in start and 'dropped' in terminal
                and start['dropped'] != terminal['dropped'])):
        return unknown

    def ancestors(parent, child_start, child_end):
        seen = set()
        while parent is not None and parent not in seen:
            if parent == task_id:
                return task['start'] < child_start <= child_end < task['end']
            seen.add(parent)
            owner = spans.get(parent)
            if not owner or not lower < owner['start'] < child_start <= child_end < owner['end']:
                return False
            child_start, child_end = owner['start'], owner['end']
            parent = owner['parent']
        return False

    repository = [span for span in spans.values() if span and span['stage'] in REPOSITORY_SPANS
                  and lower < span['start'] < span['end'] < upper
                  and ancestors(span['parent'], span['start'], span['end'])]
    result = dict(repository_spans=repository or None, admission=None)
    expected = 'repository.preview' if start.get('stage') == 'preview' else 'repository.sourcePreview'
    if sum(span['stage'] == expected and span['parent'] == task_id for span in repository) > 1:
        return result
    candidates = []
    for group in attempts:
        first = next((e for e in group if e['event'] != 'repository.admission_end'), group[0])
        key = viewer_key(first)
        if lower < key < upper and ancestors(first.get('parent'), key, key):
            candidates.append(group)
    if len(candidates) != 1:
        return result
    attempt = candidates[0]
    if (session, attempt[0]['request']) in conflicted:
        return result
    bypass = event_once(attempt, 'repository.admission_bypass')
    if bypass and len(attempt) == 1:
        reason = bypass.get('reason')
        owner = spans.get(bypass.get('parent'))
        if bypass.get('lane') not in (None, 'viewer'):
            return result
        if ((reason == 'prepared_hit' and start.get('stage') == 'preview'
             and owner and owner['stage'] == 'repository.preview' and owner['parent'] == task_id)
                or (reason == 'jpeg_full' and start.get('stage') == 'original'
                    and bypass.get('parent') == task_id)):
            result['admission'] = dict(status='bypassed', reason=reason, wait_ms=None)
        return result

    waiting = event_once(attempt, 'repository.admission_start')
    observed = event_once(attempt, 'repository.admission_end')
    if not waiting or not observed or len(attempt) != 2:
        return result
    parent = waiting.get('parent')
    owner = spans.get(parent)
    if (not owner or owner['stage'] != expected or owner['parent'] != task_id
            or observed.get('parent') != parent
            or not viewer_key(waiting) < viewer_key(observed)
            or not ancestors(parent, viewer_key(waiting), viewer_key(observed))):
        return result
    outcome, ns = observed.get('outcome'), observed.get('wait_ns')
    lane, reasons = waiting.get('lane'), observed.get('reason_bits')
    if (outcome not in ('acquired', 'cancelled', 'interrupted')
            or lane not in ('serial', 'viewer') or observed.get('lane') != lane
            or (lane == 'viewer' and (type(reasons) is not int or not 0 <= reasons <= 3))
            or type(ns) is not int or not 0 <= ns <= observed['ns'] - waiting['ns']):
        return result
    if viewer_key(observed) >= upper:
        # The main thread can end the viewer stage before the serial monitor is released.
        if (outcome == 'acquired' or terminal['event'] != 'viewer.end'
                or not terminal_key < viewer_key(observed) < next_start
                or type(start.get('dropped')) is not int
                or observed.get('dropped') != start['dropped']):
            return result
    result['admission'] = dict(status=outcome, lane=lane, wait_ms=round(ns / 1e6, 3))
    if lane == 'viewer':
        result['admission']['reason_bits'] = reasons
    return result


def viewers(groups, conflicted, spans):
    spans_by_session = collections.defaultdict(dict)
    attempts_by_session = collections.defaultdict(list)
    boundaries_by_session = collections.defaultdict(list)
    task_claims = collections.defaultdict(set)
    for span in spans:
        if span['stage'] in REPOSITORY_SPANS or span['stage'] == 'task':
            session, request = span['session'], span['request']
            same = spans_by_session[session]
            same[request] = span if request not in same else None
    for (session, request), events in groups.items():
        for event in events:
            parent = event.get('parent')
            if event['event'] == 'viewer.start' and type(parent) is int and parent > 0:
                task_claims[session, parent].add(request)
        admission = [e for e in events if e['event'] in ADMISSION_EVENTS]
        if admission:
            attempts_by_session[session].append(admission)
        boundaries_by_session[session].extend(viewer_key(e) for e in events if e['event'] == 'session')
    result = []
    for (session, request), events in groups.items():
        rows = [e for e in events if e['event'] in VIEWER_EVENTS]
        if not rows:
            continue
        opens = [e for e in rows if e['event'] == 'viewer.open']
        opened = opens[0] if len(opens) == 1 else None
        origin = opened.get('origin') if opened else None
        invalid_open = (len(opens) > 1 or (opened is not None and origin not in ('grid', 'other'))
                        or (session, request) in conflicted)
        stage_rows = {stage: [e for e in rows if e['event'] != 'viewer.open'
                              and e.get('stage') == stage] for stage in VIEWER_STAGES}
        replacement = next((e for e in stage_rows['original'] if e['event'] == 'viewer.bind'
                            and opened and viewer_key(opened) < viewer_key(e)), None)
        stages = {'preview': viewer_stage(stage_rows['preview'], opened, invalid_open, replacement),
                  'original': viewer_stage(stage_rows['original'], opened, invalid_open)}
        all_starts = [e for e in rows if e['event'] == 'viewer.start']
        for stage in VIEWER_STAGES:
            started = event_once(stage_rows[stage], 'viewer.start')
            parent = started.get('parent') if started else None
            work = dict(repository_spans=None, admission=None)
            if opened and type(parent) is int and task_claims[session, parent] == {request}:
                work = viewer_work(stage_rows[stage], all_starts, stages[stage]['status'], session,
                                   spans_by_session[session], attempts_by_session[session],
                                   boundaries_by_session[session], conflicted)
            stages[stage].update(work)
        first = min((v['open_to_frame_commit_ms'] for v in stages.values()
                     if v['open_to_frame_commit_ms'] is not None), default=None)
        result.append(dict(session=session, request=request, origin=None if invalid_open else origin,
                           open_status='invalid' if invalid_open else 'present' if opened else 'missing',
                           invalid_stage_events=sum(e['event'] != 'viewer.open'
                                                    and e.get('stage') not in VIEWER_STAGES for e in rows),
                           first_frame_commit_ms=first, **stages))
    return result


def analyze(paths):
    events, malformed = {}, 0
    conflicted = set()
    for path in paths:
        for line in pathlib.Path(path).read_text().splitlines():
            try:
                e = json.loads(line)
                key = e['session'], e['seq']
                prior = events.get(key)
                if prior is not None and prior != e:
                    for row in (prior, e):
                        if 'request' in row:
                            conflicted.add((row['session'], row['request']))
                events[key] = e
            except (ValueError, KeyError):
                malformed += 1
    ordered = sorted(events.values(), key=lambda e: (e['session'], e['ns'], e['seq']))
    groups = collections.defaultdict(list)
    for e in ordered:
        groups[e['session'], e['request']].append(e)
    def elapsed(rows, start, end):
        first = next((e['ns'] for e in rows if e['event'] == start), None)
        last = next((e['ns'] for e in rows if e['event'] == end), None)
        return round((last - first) / 1e6, 3) if first is not None and last is not None else None
    rows = []
    for (session, request), es in groups.items():
        source = next((e for e in es if e['event'] == 'image.request' and e['size'] == 1600), None)
        if source is None:
            continue
        burst = groups.get((session, source['burst']), [])
        opened = next((e for e in burst if e['event'] == 'burst.open'), None)
        committed = next((e for e in es if e['event'] == 'image.frame_commit'), None)
        # Only the first hero request after open is tap-to-first-frame.
        first = min((e['ns'] for e in ordered if e['session'] == session
                     and e['event'] == 'image.request' and e.get('burst') == source['burst']
                     and e.get('size') == 1600), default=None)
        rows.append(dict(session=session, request=request, count=opened.get('count') if opened else None,
                         format=source['format'], memory_hit=next((e['hit'] for e in es if e['event'] == 'image.memory'), None),
                         bind_ms=elapsed(es, 'image.request', 'image.bind'),
                         draw_ms=elapsed(es, 'image.request', 'image.draw'),
                         frame_commit_ms=elapsed(es, 'image.request', 'image.frame_commit'),
                         tap_to_first_frame_ms=round((committed['ns']-opened['ns'])/1e6, 3)
                         if committed and opened and source['ns'] == first else None,
                         failed=any(e['event'] == 'image.fail' for e in es),
                         discarded=any(e['event'] == 'image.discard' for e in es)))
    complete = complete_spans(groups, conflicted)
    spans = [{key: span[key] for key in ('session', 'request', 'stage', 'ms')}
             for span in complete if span['stage'] == 'lock']
    for (session, request), es in groups.items():
        queue_ms = elapsed(es, 'task.enqueue', 'task.start')
        if queue_ms is not None:
            spans.append(dict(session=session, request=request, stage='queue', ms=queue_ms))
        for e in es:
            if (e['event'].endswith('.start') and e['event'] != 'task.start'
                    and not e['event'].startswith('viewer.')):
                ms = elapsed(es, e['event'], e['event'][:-6] + '.end')
                if ms is not None:
                    spans.append(dict(session=session, request=request, stage=e['event'][:-6], ms=ms))
    return dict(events=len(ordered), malformed_lines=malformed,
                dropped=max((e.get('dropped', 0) for e in ordered), default=0),
                images=rows, viewers=viewers(groups, conflicted, complete), spans=complete,
                longest_spans=sorted(spans, key=lambda s: s['ms'], reverse=True)[:30])

if __name__ == '__main__':
    p = argparse.ArgumentParser()
    p.add_argument('files', nargs='+')
    args = p.parse_args()
    print(json.dumps(analyze(args.files), ensure_ascii=False, indent=2))
