"""Read-only technical audit and V1/V2 comparison; writes only markdown reports."""
from __future__ import annotations

import argparse
import gc
import json
from pathlib import Path
from uuid import UUID
import pandas as pd
import pyarrow.parquet as pq
from generators.profiles import assign_profiles
from generators.validation import validate_history
from generators.validation_v2 import validate_history_v2, deterministic_digest_v2

NAMES = ['transactions', 'fraud_labels', 'ledger_entries', 'final_balances']


def pct(a, b):
    return 100 * int(a) / int(b) if b else 0.0


def table(headers, rows):
    result = ['| ' + ' | '.join(map(str, headers)) + ' |', '| ' + ' | '.join(['---'] * len(headers)) + ' |']
    result.extend('| ' + ' | '.join(str(x) for x in row) + ' |' for row in rows)
    return '\n'.join(result)


def render_groups(frame, grouping):
    rows=[]
    for key, group in frame.groupby(grouping, sort=True, observed=True):
        n=len(group); bad=int(group.status.ne('COMPLETED').sum()); fraud=int(group.is_fraud.sum())
        rows.append((key, n, fraud, f'{pct(fraud,n):.2f}%', bad, f'{pct(bad,n):.2f}%'))
    return rows


def load(path, v2=False):
    fs = NAMES + (['income_transfers'] if v2 else [])
    data = [pd.read_parquet(path / (x + '.parquet')) for x in fs]
    return data, json.loads((path / 'generation_metadata.json').read_text())


def analytics(tx, labels, balances, profiles, owner_map):
    joined = tx.merge(labels, on='transfer_id', validate='one_to_one', sort=False)
    joined['profile'] = joined.from_account_id.map(owner_map).map(profiles)
    if joined.profile.isna().any(): raise ValueError('Missing source owner or profile')
    joined['day'] = joined.timestamp.dt.strftime('%Y-%m-%d')
    joined['hour'] = joined.timestamp.dt.hour
    joined['month'] = joined.timestamp.dt.strftime('%Y-%m')
    intervals = joined.groupby('from_account_id', sort=False).timestamp.diff().dt.total_seconds()
    quick = intervals.le(600)
    gaps = {str(f): (int((quick & joined.is_fraud.eq(f)).sum()), int(joined.is_fraud.eq(f).sum())) for f in (False, True)}
    mules = joined.loc[joined.scenario.eq('money_mule')]
    mule_dest = mules.to_account_id.value_counts()
    top_mule = int(mule_dest.iloc[0]) if len(mule_dest) else 0
    top_all = joined.to_account_id.value_counts()
    completed = joined.status.eq('COMPLETED')
    hourly = render_groups(joined, 'hour')
    daily = render_groups(joined, 'day')
    monthly = render_groups(joined, 'month')
    profile = render_groups(joined, 'profile')
    amount = {str(flag): group.amount_minor.quantile([0,.5,.9,.95,.99,1]).div(100).to_dict() for flag,group in joined.groupby('is_fraud')}
    values_by_class = [set(joined.loc[joined.is_fraud.eq(f), 'amount_minor']) for f in (False, True)]
    overlap = values_by_class[0] & values_by_class[1]
    fraud_overlap = int(joined.loc[joined.is_fraud, 'amount_minor'].isin(overlap).sum())
    out = {'count': len(joined), 'fraud':int(joined.is_fraud.sum()), 'completed':int(completed.sum()),
           'failed':int((~completed).sum()), 'failure_reasons': joined.failure_reason.value_counts(dropna=False).to_dict(),
           'scenario':joined.scenario.value_counts().to_dict(), 'daily':daily,'hourly':hourly,'monthly':monthly,'profile':profile,
           'gaps':gaps,'mule_total':len(mules),'mule_top':top_mule,'receiver_top':int(top_all.iloc[0]),
           'source_accounts':int(joined.from_account_id.nunique()),'dest_accounts':int(joined.to_account_id.nunique()),
           'source_clients':int(joined.from_account_id.map(owner_map).nunique()), 'amounts':amount, 'fraud_overlap':fraud_overlap,
           'unique_timestamps':int(joined.timestamp.nunique())}
    customer_balances = balances[balances.account_type.eq('CUSTOMER')] if 'account_type' in balances else balances
    customer_balances = customer_balances.copy()
    customer_balances['profile'] = customer_balances.account_id.map(owner_map).map(profiles)
    if customer_balances.profile.isna().any(): raise ValueError('Missing balance owner/profile')
    out['balance_by_profile'] = [(p, len(g), round(float(g.initial_balance_minor.median())/100,2), round(float(g.final_balance_minor.median())/100,2)) for p,g in customer_balances.groupby('profile',sort=True)]
    out['low_balance'] = int(customer_balances.final_balance_minor.lt(10_000).sum())
    total = sum(map(int, customer_balances.final_balance_minor))
    k=max(1,(len(customer_balances)+99)//100)
    out['top1_percent'] = 100*sum(map(int,customer_balances.final_balance_minor.nlargest(k)))/total if total else 0.0
    return out


def main():
    p=argparse.ArgumentParser()
    p.add_argument('--v1-dir', type=Path, default=Path('data/full_500k'))
    p.add_argument('--v2-dir', type=Path, default=Path('data/full_500k_v2'))
    p.add_argument('--reports', type=Path, default=Path('reports'))
    p.add_argument('--elapsed-seconds', type=float)
    p.add_argument('--peak-rss-bytes', type=int)
    args=p.parse_args()
    frames, meta=load(args.v2_dir, True)
    tx, labels, ledger, balances, incomes=frames
    metrics=validate_history_v2(*frames, expected_count=meta['count'], expected_fraud_count=meta['fraud_count'],start=meta['start'],end=meta['end'])
    digest=deterministic_digest_v2(*frames)
    if meta.get('content_sha256') != digest: raise ValueError('V2 metadata content digest mismatch')
    cust = balances.loc[balances.account_type.eq('CUSTOMER')]
    owners = dict(zip(cust.account_id.astype(str), cust.customer_id.astype(str), strict=True))
    if len(owners) != len(cust) or cust.customer_id.isna().any(): raise ValueError('Missing customer account owner')
    profiles = {str(k):v for k,v in assign_profiles(set(owners.values()), meta['seed']).items()}
    v2=analytics(tx, labels, balances, profiles, owners)
    v2['incomes']=len(incomes); v2['income_minor']=sum(map(int,incomes.amount_minor))
    v2['incomes_by_month']=[(m,len(g),round(sum(map(int,g.amount_minor))/100,2)) for m,g in incomes.groupby(incomes.timestamp.dt.strftime('%Y-%m'))]
    v2['income_by_type']=[(kind,len(g),round(sum(map(int,g.amount_minor))/100,2)) for kind,g in incomes.groupby('income_type')]
    v2['income_quantile'] = incomes.amount_minor.quantile([0,.5,.9,.99,1]).div(100).to_dict()
    v2['income_customers'] = int(incomes.to_account_id.map(owners).nunique())
    v2['income_accounts'] = int(incomes.to_account_id.nunique())
    v2['income_total_balance_initial'] = sum(map(int,balances.initial_balance_minor))
    v2['income_total_balance_final'] = sum(map(int,balances.final_balance_minor))
    v2['initial_customer_total']=sum(map(int,cust.initial_balance_minor))
    v2['final_customer_total']=sum(map(int,cust.final_balance_minor))
    v2['initial_system_total']=sum(map(int,balances.loc[balances.account_type.eq('SYSTEM'),'initial_balance_minor']))
    v2['final_system_total']=sum(map(int,balances.loc[balances.account_type.eq('SYSTEM'),'final_balance_minor']))
    v2['ledger_count']=len(ledger)
    v2['size']=sum((args.v2_dir/(x+'.parquet')).stat().st_size for x in NAMES+['income_transfers']) + (args.v2_dir/'generation_metadata.json').stat().st_size
    schemas=[]
    for name,frame in zip(NAMES+['income_transfers'], frames,strict=True):
        schema = pq.read_schema(args.v2_dir/(name+'.parquet'))
        nulls={k:int(v) for k,v in frame.isna().sum().items() if v}
        schemas.append((name,len(frame),str(schema.remove_metadata()).replace('\n','; '),json.dumps(nulls,ensure_ascii=False),int(frame.duplicated().sum())))
    time_range=(tx.timestamp.min(), tx.timestamp.max(), incomes.timestamp.min() if len(incomes) else None, incomes.timestamp.max() if len(incomes) else None)
    del tx,labels,ledger,balances,incomes,frames,cust
    gc.collect()
    old, oldmeta=load(args.v1_dir)
    validate_history(*old,expected_count=oldmeta['count'],expected_fraud_count=oldmeta['fraud_count'],start=oldmeta['start'],end=oldmeta['end'])
    v1=analytics(old[0], old[1], old[3], profiles, owners)
    v1['incomes']=0;v1['ledger_count']=len(old[2]);v1['size']=sum((args.v1_dir/(x+'.parquet')).stat().st_size for x in NAMES)+(args.v1_dir/'generation_metadata.json').stat().st_size
    headers=['Период/профиль', 'Всего', 'Fraud', 'Fraud %', 'Не завершено', 'Не завершено %']
    args.reports.mkdir(parents=True, exist_ok=True)
    appendix=['# V2: таблицы аудита', '', '## По дням UTC', '', table(headers,v2['daily']), '', '## По часам UTC', '', table(headers,v2['hourly']), '', '## По месяцам UTC', '', table(headers,v2['monthly']), '', '## По профилям отправителей', '', table(headers,v2['profile']), '', '## Медианные балансы счетов по профилям, RUB', '', table(['Профиль','Счетов','Начальный','Конечный'],v2['balance_by_profile']), '', '## Поступления по месяцам', '', table(['Месяц UTC','Количество','RUB'],v2['incomes_by_month']), '', '## Поступления по типам', '', table(['Тип','Количество','RUB'],v2['income_by_type'])]
    (args.reports/'audit_tables_v2.md').write_text('\n'.join(appendix)+'\n')
    allsize=lambda n: f'{n/1024/1024:.2f} MiB'
    comp=[('Клиентские операции',v1['count'],v2['count']),('Поступления',0,v2['incomes']),('Normal',v1['count']-v1['fraud'],v2['count']-v2['fraud']),('Fraud',v1['fraud'],v2['fraud']),('COMPLETED',v1['completed'],v2['completed']),('Не завершено',v1['failed'],v2['failed']),('Не завершено %',f"{pct(v1['failed'],v1['count']):.2f}%",f"{pct(v2['failed'],v2['count']):.2f}%"),('Проводки',v1['ledger_count'],v2['ledger_count']),('Счета <100 RUB',v1['low_balance'],v2['low_balance']),('Money Mule: максимум на одном получателе',f"{v1['mule_top']}/{v1['mule_total']}",f"{v2['mule_top']}/{v2['mule_total']}"),('Интервал ≤10 мин normal',f"{pct(*v1['gaps']['False']):.2f}%",f"{pct(*v2['gaps']['False']):.2f}%"),('Интервал ≤10 мин fraud',f"{pct(*v1['gaps']['True']):.2f}%",f"{pct(*v2['gaps']['True']):.2f}%"),('Top 1% клиентских остатков',f"{v1['top1_percent']:.2f}%",f"{v2['top1_percent']:.2f}%"),('Финансовая целостность','валидация пройдена','валидация пройдена'),('Время','10,95 с (со слов пользователя; метод неизвестен)',f"{meta.get('generation_seconds', 0):.2f} с моделирование; {args.elapsed_seconds:.2f} с процесс целиком" if args.elapsed_seconds is not None else 'нет внешнего замера'),('Пик памяти','нет замера',f'{args.peak_rss_bytes/1024/1024:.2f} MiB' if args.peak_rss_bytes is not None else 'нет замера'),('Размер датасета',allsize(v1['size']),allsize(v2['size']))]
    comparison=['# V1 и V2: сравнение', '', table(['Показатель','V1','V2'],comp), '', '## По месяцам: число и доля незавершённых', '', table(['Месяц','V1 всего','V1 не завершено','V1 доля','V2 всего','V2 не завершено','V2 доля'],[(x[0],x[1],x[4],x[5],y[1],y[4],y[5]) for x,y in zip(v1['monthly'],v2['monthly'],strict=True)]), '', '## Медианные балансы клиентов по профилям, RUB', '', table(['Профиль','Счетов','V1 начальный','V1 конечный','V2 начальный','V2 конечный'],[(x[0],x[1],x[2],x[3],y[2],y[3]) for x,y in zip(v1['balance_by_profile'],v2['balance_by_profile'],strict=True)]), '', 'V2 добавляет финансирование с системного счёта; V1 — замкнутая клиентская система без притока. Сравнение не является контролируемой оценкой реализма: сценарии и распределения изменены, а метки искусственные. `≤10 минут` — среди всех попыток в классе; для первой попытки счёта предыдущий интервал отсутствует. Замеры времени не сопоставимы напрямую: способ замера V1 не указан, V2 моделирование — внутренний таймер, процесс — wall time через /usr/bin/time; пик RSS измерен отдельно через /usr/bin/time.']
    (args.reports/'comparison_v1_v2.md').write_text('\n'.join(comparison)+'\n')
    tech=['# Технический аудит History Generator V2', '', 'Проверка выполнена по Parquet, без изменения банковской базы и обучения модели.', '', '## Решение', '', 'Финансовая валидация V2 выполнена на полном датасете; см. ограничения ML и импорта ниже. Валидация не подтверждает реализм синтетических сценариев.', '', '## Структура', '', table(['Файл','Строк','Arrow-схема','Пропуски по полям','Дубли строк'],schemas), '', f"Проверено {metrics['operations']} клиентских попыток, {metrics['fraud']} fraud, {metrics['incomes']} поступлений и {metrics['ledger_entries']} проводок; все transfer_id уникальны на объединении, клиентские labels соответствуют transfer_id один к одному, у доходов меток нет. Время операций: {time_range[0]} — {time_range[1]}; доходов: {time_range[2]} — {time_range[3]}.", '', '## Финансы и время', '', f"Начальная сумма клиентов {v2['initial_customer_total']/100:,.2f} RUB, системного счёта {v2['initial_system_total']/100:,.2f} RUB; конечная клиентов {v2['final_customer_total']/100:,.2f} RUB, системного счёта {v2['final_system_total']/100:,.2f} RUB. Сумма всех остатков: {v2['income_total_balance_initial']/100:,.2f} → {v2['income_total_balance_final']/100:,.2f} RUB. Поступления: {v2['incomes']} на {v2['income_minor']/100:,.2f} RUB, {v2['income_customers']} клиентов, {v2['income_accounts']} счетов.", '', 'Независимый валидатор replay проверил event_sequence в общей хронологии, отсутствие проводок отказов, пары по каждому завершённому событию, суммы и направления, ограничения по валюте/статусам/датам/лимитам, промежуточный баланс после каждой записи и итоговый баланс каждого счёта, а также нулевую сумму по валюте. Системный счёт может иметь отрицательный баланс; клиентские — нет.', '', f"Digest по содержимому всех пяти таблиц совпадает с metadata: `{digest}`. Совпадение не является независимым повтором генерации; воспроизводимость требует того же снимка и версий зависимостей.", '', '## Распределения и отказы', '', f"Завершено {v2['completed']}, не завершено {v2['failed']} ({pct(v2['failed'],v2['count']):.2f}%). Причины: `{v2['failure_reasons']}`. Fraud-сценарии: `{v2['scenario']}`. Источники: {v2['source_clients']} клиентов и {v2['source_accounts']} счетов; получатели: {v2['dest_accounts']} счетов.", '', f"Суммы по классам в RUB — квантили min/p50/p90/p95/p99/max: normal `{v2['amounts']['False']}`; fraud `{v2['amounts']['True']}`. Совпадающие точные значения сумм между классами покрывают {v2['fraud_overlap']} fraud. Квантили доходов: `{v2['income_quantile']}`. Развёрнутые дневные и часовые таблицы — в audit_tables_v2.md.", '', '## Утечки и ограничения', '', f"Максимум попыток Money Mule одному получателю: {v2['mule_top']} из {v2['mule_total']}; максимум всех попыток одному получателю — {v2['receiver_top']}. Интервалы до предыдущей попытки того же счёта ≤10 минут: normal {pct(*v2['gaps']['False']):.2f}%, fraud {pct(*v2['gaps']['True']):.2f}%. Числа описывают синтетический сценарий, не доказательство отсутствия shortcuts.", '', 'Не включать в признаки fraud_labels, scenario, исход операции status/failure_reason, проводку текущей операции или будущий остаток. Сырые transfer_id, UUID/номера счетов и точные timestamp позволяют запоминание; строить причинно доступные признаки с point-in-time и оценивать с временным разбиением и разбиением по сущностям. Перекрытие распределений не доказывает невозможности идеального произвольного правила по одному признаку. Точное время операции доступно на этапе скоринга; час/день и история должны вычисляться без будущих событий.', '', '## Совместимость с PostgreSQL', '', 'Это локальный синтетический набор, не выполнен импорт. Для будущего импортёра нужно согласовать соответствие income_transfers и клиентских transfers существующей схеме: заполнить initiator_id, idempotency_key, request_hash по правилам Java, created_at/updated_at/completed_at; суммы и остатки копеек переводить в NUMERIC без float. Системные поступления не входят в клиентскую целевую метку. Ledger вставлять в общей последовательности с штатным sequence; применить баланс и выполнить сверку в одной транзакции. Не отключать триггеры и FK, не подделывать audit_log; отдельно хранить labels с ограничением доступа. До импорта — повторить проверку банковского исходного снимка и реализовать защищённый staging с идемпотентностью.', '', 'Готовность к EDA: да, с явной пометкой синтетики и исследованием shortcuts. Готовность к разработке импортёра: да, в отдельном изолированном окружении и при покрытии сверками. Готовность к выполнению импорта: нет, нужен реализованный и проверенный механизм и отдельное решение.', '', 'Сравнение с V1 — comparison_v1_v2.md; развёрнутые таблицы — audit_tables_v2.md.']
    (args.reports/'technical_audit_v2.md').write_text('\n'.join(tech)+'\n')
    print(json.dumps({'v2_validation':metrics,'v1_completed':v1['completed'],'v2_completed':v2['completed'],'v2_incomes':v2['incomes'],'v1_failure_pct':pct(v1['failed'],v1['count']),'v2_failure_pct':pct(v2['failed'],v2['count']),'v1_mule_top':v1['mule_top'],'v2_mule_top':v2['mule_top'],'v1_gap_normal':pct(*v1['gaps']['False']),'v2_gap_normal':pct(*v2['gaps']['False']),'v1_gap_fraud':pct(*v1['gaps']['True']),'v2_gap_fraud':pct(*v2['gaps']['True']),'reports':str(args.reports)},ensure_ascii=False))


if __name__ == '__main__':
    main()
