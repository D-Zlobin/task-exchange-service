#!/usr/bin/env python3
"""Детерминированный генератор демонстрационного датасета Secreate (WP-07-01).

Создаёт версионируемый план и SQL-сценарии для двух независимых PostgreSQL:
основной БД (tasks/очередь/операции/результаты/история) и БД эмулятора
(external_task/incoming_operation/execution/result/доставки/аудит).

Свойства:
- ровно 5000 исходных заданий, реалистичное покрытие состояний (см. CATEGORIES);
- все UUID детерминированы (uuid5 от datasetVersion/seed/индекса); выборы полей
  через splitmix64 PRNG, привязанный к (seed, индекс задания);
- времена относительно --base-time (по умолчанию текущее UTC); категории
  «ожидания» получают next_attempt_at в будущем, чтобы снапшот оставался
  стабильным для проверок, а планировщик дорабатывал их позже;
- SQL идемпотентен: повторное применение не создаёт дублей и не откатывает
  живое состояние (ON CONFLICT DO NOTHING / монотонные UPDATE).

Канонический манифест (counts + contentHash) не зависит от времени запуска:
два прогона с тем же seed дают одинаковый canonical-раздел.

Использование:
    python3 demo_generator.py --seed 1 --base-time 2026-12-09T12:00:00Z \
        --out-main /tmp/demo-main.sql --out-emulator /tmp/demo-emulator.sql \
        --plan /tmp/demo-plan.json
"""

from __future__ import annotations

import argparse
import hashlib
import json
import uuid
from dataclasses import dataclass, field
from datetime import datetime, timedelta, timezone

DATASET_VERSION = 1
DEFAULT_SEED = 1
SOURCE_TASK_COUNT = 5000

# Фиксированный namespace демонстрационных UUID (не зависит от окружения).
DEMO_NAMESPACE = uuid.UUID("7d2c4e6f-8001-4f45-9a1b-3dd16a9a01f4")

# Нагрузочные учётные записи — те же, что в миграции V7 основной БД
# (backend/src/main/resources/db/migration/V7__seed_load_demo_users.sql).
LOAD_INITIATORS = [
    ("load-initiator-%02d" % i, "00000000-0000-0000-0000-0000000001%02x" % i)
    for i in range(1, 15)
]
LOAD_OPERATORS = [
    ("load-operator-%02d" % i, "00000000-0000-0000-0000-0000000002%02x" % i)
    for i in range(1, 5)
]
LOAD_MANAGERS = [
    ("load-manager-%02d" % i, "00000000-0000-0000-0000-0000000003%02x" % i)
    for i in range(1, 3)
]

# Категории датасета: (имя, число заданий). Порядок задаёт диапазоны индексов.
CATEGORIES = [
    ("pending_send", 400),                  # создано, ещё не отправлялось
    ("pending_retry", 500),                 # временные ошибки, ожидание повтора
    ("pending_result", 700),                # приём подтверждён, результат ждёт ручной доставки
    ("action_required", 250),               # постоянная ошибка содержимого, без копии
    ("action_required_origin", 150),        # постоянная ошибка; есть исправленная копия
    ("corrected_copy_success", 150),        # исправленные копии, фактический успех
    ("success_simple", 1300),               # актуальный фактический успех
    ("success_after_retry", 400),           # успех после временных ошибок / потери ответа
    ("success_duplicates", 200),            # успех с намеренной повторной доставкой результата
    ("failure_actual", 350),                # актуальная ошибка исполнения
    ("corrected_failure", 100),             # успех заменён поздним исправленным FAILURE
    ("failure_then_success", 100),          # FAILURE, затем поздний исправленный SUCCESS
    ("manually_closed_no_acceptance", 150), # закрыто оператором без подтверждения приёма
    ("manually_closed_accepted", 100),      # приём подтверждён, закрыто без результата
    ("manually_closed_late_success", 100),  # закрыто, затем поздний успешный результат
    ("manually_closed_after_failure", 50),  # фактическая ошибка исполнения, затем закрыто
]

CLOSE_REASONS = [
    "Заказчик отказался от исполнения, задача закрыта по согласованию",
    "Дублирует задание из смежной системы, повторная обработка не требуется",
    "Требования изменены, задание устарело",
    "Исполнение признано невозможным на текущем контуре",
    "Заявка обработана вручную в смежной системе",
]

TITLE_TEMPLATES = [
    "Согласовать договор поставки оборудования, лот {n}",
    "Подготовить сводный отчёт по проекту, этап {n}",
    "Организовать доставку образцов продукции, партия {n}",
    "Проверить акты выполненных работ, период {m}",
    "Сформировать заявку на закупку расходных материалов №{n}",
    "Согласовать график поставки по контракту {n}",
    "Подготовить пакет документов для тендера, лот {n}",
    "Провести сверку остатков на складе, период {m}",
    "Оформить претензию поставщику по накладной {n}",
    "Запланировать инвентаризацию, секция {n}",
    "Подготовить презентацию результатов квартала, блок {n}",
    "Согласовать изменение спецификации, редакция {n}",
    "Организовать обучение сотрудников отдела, поток {n}",
    "Проверить качество входящей партии, партия {n}",
    "Подготовить ответ на запрос службы безопасности №{n}",
    "Сформировать реестр счетов за услуги связи, месяц {m}",
]

DESCRIPTION_TEMPLATES = [
    "Прошу рассмотреть и согласовать заявку в установленном порядке. "
    "Исходные документы и согласующие листы оформлены во внутренней системе учёта.",
    "Заявка сформирована по результатам планёрки отдела. Требуется проверка "
    "прилагаемых данных и подтверждение возможности исполнения в текущем периоде.",
    "Прошу обработать обращение в приоритетном порядке: срок исполнения ограничен "
    "графиком смежных работ. Детали приведены в приложенной спецификации.",
    "Очередная итерация регулярной операции. Оснований для внеплановой проверки нет, "
    "контрольные суммы предыдущего периода сошлись.",
    "Задача создана в рамках перевода регламентных операций на единый контур. "
    "Прошу подтвердить приём и сообщить ожидаемый срок исполнения.",
]

MASK64 = (1 << 64) - 1


class Rng:
    """splitmix64: компактный детерминированный PRNG (стабилен между версиями Python)."""

    def __init__(self, seed: int):
        self.state = seed & MASK64

    def next(self) -> int:
        self.state = (self.state + 0x9E3779B97F4A7C15) & MASK64
        z = self.state
        z = ((z ^ (z >> 30)) * 0xBF58476D1CE4E5B9) & MASK64
        z = ((z ^ (z >> 27)) * 0x94D049BB133111EB) & MASK64
        return z ^ (z >> 31)

    def randint(self, lo: int, hi: int) -> int:
        return lo + self.next() % (hi - lo + 1)

    def chance(self, probability: float) -> bool:
        return (self.next() % 1_000_000) < int(probability * 1_000_000)

    def choice(self, items):
        return items[self.next() % len(items)]


def mix64(*values: int) -> int:
    out = 0x243F6A8885A308D3
    for value in values:
        out = (out ^ value) & MASK64
        out = ((out << 13) | (out >> 51)) & MASK64
        out = (out * 0x9E3779B97F4A7C15 + 0x517CC1B727220A95) & MASK64
    return out


def det_uuid(*parts) -> uuid.UUID:
    return uuid.uuid5(DEMO_NAMESPACE, "/".join(str(p) for p in parts))


def fmt_ts(value: datetime) -> str:
    return value.astimezone(timezone.utc).strftime("%Y-%m-%d %H:%M:%S.%f") + "+00"


def sql_literal(value) -> str:
    if value is None:
        return "NULL"
    if isinstance(value, bool):
        return "TRUE" if value else "FALSE"
    if isinstance(value, (int, float)):
        return str(value)
    if isinstance(value, datetime):
        return "'" + fmt_ts(value) + "'"
    return "'" + str(value).replace("'", "''") + "'"


def json_literal(value: str) -> str:
    return sql_literal(value) + "::jsonb"


# ---------------------------------------------------------------------------
# План задания
# ---------------------------------------------------------------------------

@dataclass
class OperationPlan:
    attempt_no: int
    operation_id: uuid.UUID
    correlation_id: uuid.UUID
    trigger: str                    # SCHEDULER | MANUAL_RETRY
    operator_index: int | None      # индекс в LOAD_OPERATORS для MANUAL_RETRY
    sent_at: datetime
    outcome: str                    # ACCEPTED | TEMPORARY | PERMANENT | LOST
    error_class: str | None
    response_status: str | None
    error_detail: str | None
    duration_ms: int
    emu_outcome: str                # ACCEPTED | TEMPORARY_ERROR | PERMANENT_REJECTION
    emu_error_code: str | None
    emu_error_message: str | None
    sync_response_lost: bool


@dataclass
class ResultReceipt:
    result_key: str
    result_id: uuid.UUID
    origin: str                     # EXECUTION | CORRECTED
    outcome: str                    # SUCCESS | FAILURE
    occurred_at: datetime
    received_at: datetime
    correlation_id: uuid | None
    operation_attempt: int | None   # номер операции для EXECUTION, None для CORRECTED
    duplicate: bool = False         # намеренная повторная доставка того же result_id
    external_seq: int = 0           # плановый seq результата во внешнем журнале
    receive_sequence: int = 0       # монотонный порядок получения (назначается ниже)


@dataclass
class InboundScenario:
    public_id: uuid.UUID
    error_class: str
    auth_passed: bool
    received_at: datetime
    known_index: int | None = None  # задание-дублёр для reprocess/просмотра
    resolved: bool = False
    resolved_by: int | None = None
    resolved_at: datetime | None = None
    resolve_reason: str | None = None
    reprocess_receipt: ResultReceipt | None = None
    attempt_outcome: str | None = None   # SUCCESS для reprocess
    action_key: uuid.UUID | None = None


@dataclass
class TaskPlan:
    index: int
    category: str
    business_task_id: uuid.UUID
    initiator_index: int
    title: str
    description: str
    created_at: datetime
    origin_index: int | None = None
    operations: list = field(default_factory=list)
    accepted_at: datetime | None = None
    receipts: list = field(default_factory=list)
    queue_state: str = "PENDING_SEND"
    queue_next_attempt: datetime | None = None
    queue_last_error_class: str | None = None
    queue_last_error_at: datetime | None = None
    closure: tuple | None = None    # (operator_index, reason, closed_at)
    manual_retry_key: uuid.UUID | None = None
    error_history: list = field(default_factory=list)  # (at, operator_index, public_id)
    # эмулятор
    emu_status: str | None = None   # None — задания нет во внешней системе
    emu_temp_failures: int = 0
    emu_execution: tuple | None = None   # (outcome, started_at, completed_at, trigger_attempt)
    emu_results: list = field(default_factory=list)


def make_operation(plan: TaskPlan, attempt_no: int, sent_at: datetime, outcome: str,
                   rng: Rng, trigger: str = "SCHEDULER", operator_index: int | None = None) -> OperationPlan:
    error_class = None
    response_status = None
    error_detail = None
    emu_outcome = "ACCEPTED"
    emu_code = None
    emu_message = None
    sync_lost = False
    duration = rng.randint(25, 240)
    if outcome == "TEMPORARY":
        kind = rng.choice(["TEMPORARY_REJECT", "TEMPORARY_UNAVAILABLE", "TIMEOUT"])
        error_class = kind
        emu_outcome = "TEMPORARY_ERROR"
        emu_code = "TEMPORARILY_UNAVAILABLE"
        emu_message = "Внешний сервис временно недоступен, повторите попытку позже"
        if kind == "TEMPORARY_REJECT":
            response_status = "REJECTED_TEMPORARY"
            error_detail = "Временный отказ внешнего сервиса (HTTP 503)"
        elif kind == "TEMPORARY_UNAVAILABLE":
            error_detail = "Внешний сервис недоступен: соединение отклонено"
        else:
            duration = rng.randint(1500, 5000)
            error_detail = "Превышен таймаут ожидания ответа внешнего сервиса"
    elif outcome == "PERMANENT":
        error_class = "PERMANENT_CONTENT_REJECT"
        response_status = "REJECTED_PERMANENT"
        error_detail = "Внешний сервис отклонил содержимое задания (HTTP 422)"
        emu_outcome = "PERMANENT_REJECTION"
        emu_code = "PERMANENT_CONTENT_REJECTION"
        emu_message = "Содержимое задания отклонено внешним сервисом"
    elif outcome == "LOST":
        error_class = "LOST_RESPONSE"
        error_detail = "Синхронный ответ о приёме потерян после обработки внешней системой"
        sync_lost = True
    return OperationPlan(
        attempt_no=attempt_no,
        operation_id=det_uuid("v", DATASET_VERSION, "task", plan.index, "op", attempt_no),
        correlation_id=det_uuid("v", DATASET_VERSION, "task", plan.index, "op", attempt_no, "correlation"),
        trigger=trigger,
        operator_index=operator_index,
        sent_at=sent_at,
        outcome=outcome,
        error_class=error_class,
        response_status=response_status,
        error_detail=error_detail,
        duration_ms=duration,
        emu_outcome=emu_outcome,
        emu_error_code=emu_code,
        emu_error_message=emu_message,
        sync_response_lost=sync_lost,
    )


def add_execution_result(plan: TaskPlan, rng: Rng, preset: str, outcome: str,
                         trigger_attempt: int, occurred_at: datetime) -> dict:
    """Однократное исполнение и первичный результат эмулятора."""
    key = "r%d" % (len(plan.emu_results) + 1)
    result_id = det_uuid("v", DATASET_VERSION, "task", plan.index, "result", key)
    started = occurred_at - timedelta(milliseconds=rng.randint(120, 1800))
    plan.emu_execution = (outcome, started, occurred_at, trigger_attempt)
    result = {
        "key": key,
        "result_id": result_id,
        "origin": "EXECUTION",
        "outcome": outcome,
        "occurred_at": occurred_at,
        "created_at": occurred_at + timedelta(milliseconds=rng.randint(5, 80)),
        "preset": preset,
        "correlation_id": plan.operations[trigger_attempt - 1].correlation_id,
        "origin_attempt": trigger_attempt,
        "corrected": False,
        "planned_seq": 0,
    }
    plan.emu_results.append(result)
    plan.emu_status = "EXECUTION_SUCCEEDED" if outcome == "SUCCESS" else "EXECUTION_FAILED"
    return result


def add_corrected_result(plan: TaskPlan, rng: Rng, outcome: str,
                         occurred_at: datetime, created_at: datetime) -> dict:
    key = "corr%d" % (len(plan.emu_results) + 1)
    result_id = det_uuid("v", DATASET_VERSION, "task", plan.index, "result", key)
    result = {
        "key": key,
        "result_id": result_id,
        "origin": "CORRECTED",
        "outcome": outcome,
        "occurred_at": occurred_at,
        "created_at": created_at,
        "preset": "NORMAL",
        "correlation_id": None,
        "origin_attempt": None,
        "corrected": True,
        "planned_seq": 0,
        "idempotency_key": det_uuid("v", DATASET_VERSION, "task", plan.index, "emu-key", "result-create"),
    }
    plan.emu_results.append(result)
    plan.emu_status = "EXECUTION_SUCCEEDED" if outcome == "SUCCESS" else "EXECUTION_FAILED"
    return result


def add_receipt(plan: TaskPlan, result: dict, received_at: datetime,
                duplicate: bool = False) -> ResultReceipt:
    receipt = ResultReceipt(
        result_key=result["key"],
        result_id=result["result_id"],
        origin=result["origin"],
        outcome=result["outcome"],
        occurred_at=result["occurred_at"],
        received_at=received_at,
        correlation_id=result["correlation_id"],
        operation_attempt=result["origin_attempt"],
        duplicate=duplicate,
        external_seq=result["planned_seq"],
    )
    plan.receipts.append(receipt)
    return receipt


# ---------------------------------------------------------------------------
# Категорийные сценарии
# ---------------------------------------------------------------------------

def build_pending_send(plan: TaskPlan, rng: Rng, base_time: datetime) -> None:
    plan.created_at = base_time - timedelta(seconds=rng.randint(5, 600))
    plan.queue_state = "PENDING_SEND"
    # Отправка строго после применения seed (горизонт минимум 30 минут):
    # планировщик (тик 1 с) не трогает снапшот во время проверок и П01,
    # а дорабатывает задания позже в штатном режиме.
    plan.queue_next_attempt = base_time + timedelta(minutes=rng.randint(30, 90))
    plan.emu_status = None


def build_pending_retry(plan: TaskPlan, rng: Rng, base_time: datetime) -> None:
    attempts = rng.randint(1, 4)
    plan.created_at = base_time - timedelta(hours=rng.randint(1, 48))
    cursor = plan.created_at
    for attempt in range(1, attempts + 1):
        cursor += timedelta(seconds=rng.randint(20, 90))
        plan.operations.append(make_operation(plan, attempt, cursor, "TEMPORARY", rng))
    plan.queue_state = "PENDING_RETRY"
    plan.queue_last_error_class = "TEMPORARY"
    plan.queue_last_error_at = cursor
    # Экспоненциальная пауза с потолком 300 с и jitter (аналог DeliveryBackoffPolicy).
    backoff = min(2 ** (attempts - 1) * 2, 300)
    plan.queue_next_attempt = max(
        cursor + timedelta(seconds=int(backoff * rng.randint(60, 140) / 100)),
        base_time + timedelta(minutes=rng.randint(30, 90)),
    )
    plan.emu_status = "NOT_ACCEPTED"
    plan.emu_temp_failures = attempts


def build_pending_result(plan: TaskPlan, rng: Rng, base_time: datetime) -> None:
    # Приём под пресетом MANUAL_RESULT_DELIVERY: исполнение успешно, результат
    # ждёт ручной доставки владельцем (MANUAL/PENDING — диспетчер не трогает).
    plan.created_at = base_time - timedelta(hours=rng.randint(1, 72), minutes=rng.randint(0, 59))
    sent = plan.created_at + timedelta(seconds=rng.randint(3, 40))
    plan.operations.append(make_operation(plan, 1, sent, "ACCEPTED", rng))
    plan.accepted_at = sent
    plan.queue_state = "PENDING_RESULT"
    plan.emu_status = "ACCEPTED"
    result = add_execution_result(plan, rng, "MANUAL_RESULT_DELIVERY", "SUCCESS", 1,
                                  sent + timedelta(milliseconds=rng.randint(300, 2500)))
    result["delivery_mode"] = "MANUAL"
    result["delivery_status"] = "PENDING"


def build_action_required(plan: TaskPlan, rng: Rng, base_time: datetime) -> None:
    plan.created_at = base_time - timedelta(days=rng.randint(1, 25))
    sent = plan.created_at + timedelta(seconds=rng.randint(3, 60))
    plan.operations.append(make_operation(plan, 1, sent, "PERMANENT", rng))
    plan.queue_state = "ACTION_REQUIRED"
    plan.queue_last_error_class = "PERMANENT_CONTENT"
    plan.queue_last_error_at = sent
    plan.emu_status = "REJECTED_CONTENT"


def build_corrected_copy_success(plan: TaskPlan, rng: Rng, base_time: datetime) -> None:
    plan.created_at = base_time - timedelta(days=rng.randint(0, 12), hours=rng.randint(0, 20))
    sent = plan.created_at + timedelta(seconds=rng.randint(3, 60))
    plan.operations.append(make_operation(plan, 1, sent, "ACCEPTED", rng))
    plan.accepted_at = sent
    result = add_execution_result(plan, rng, "NORMAL", "SUCCESS", 1,
                                  sent + timedelta(milliseconds=rng.randint(300, 2500)))
    result["delivery_mode"] = "AUTOMATIC"
    result["delivery_status"] = "DELIVERED"
    add_receipt(plan, result, result["created_at"] + timedelta(seconds=rng.randint(1, 5)))
    plan.queue_state = "PROCESSING_COMPLETED"


def build_success_simple(plan: TaskPlan, rng: Rng, base_time: datetime, min_age_days: int = 0) -> None:
    plan.created_at = base_time - timedelta(days=rng.randint(min_age_days, 29), hours=rng.randint(0, 23))
    sent = plan.created_at + timedelta(seconds=rng.randint(3, 90))
    plan.operations.append(make_operation(plan, 1, sent, "ACCEPTED", rng))
    plan.accepted_at = sent
    result = add_execution_result(plan, rng, "NORMAL", "SUCCESS", 1,
                                  sent + timedelta(milliseconds=rng.randint(300, 2500)))
    result["delivery_mode"] = "AUTOMATIC"
    result["delivery_status"] = "DELIVERED"
    add_receipt(plan, result, result["created_at"] + timedelta(seconds=rng.randint(1, 5)))
    plan.queue_state = "PROCESSING_COMPLETED"


def build_success_after_retry(plan: TaskPlan, rng: Rng, base_time: datetime) -> None:
    plan.created_at = base_time - timedelta(days=rng.randint(0, 25), hours=rng.randint(0, 20))
    cursor = plan.created_at
    attempts = rng.randint(2, 4)
    lost_response = rng.chance(0.3) and attempts >= 2
    for attempt in range(1, attempts + 1):
        cursor += timedelta(seconds=rng.randint(30, 600))
        is_final = attempt == attempts
        trigger, operator_index = "SCHEDULER", None
        if is_final and rng.chance(0.2):
            trigger, operator_index = "MANUAL_RETRY", rng.randint(0, len(LOAD_OPERATORS) - 1)
            plan.manual_retry_key = det_uuid("v", DATASET_VERSION, "task", plan.index, "action-key", "retry")
        if is_final:
            outcome = "ACCEPTED"
        elif lost_response and attempt == attempts - 1:
            outcome = "LOST"
        else:
            outcome = "TEMPORARY"
        operation = make_operation(plan, attempt, cursor, outcome, rng,
                                   trigger=trigger, operator_index=operator_index)
        plan.operations.append(operation)
        if outcome == "TEMPORARY":
            plan.emu_temp_failures += 1
    plan.accepted_at = cursor
    result = add_execution_result(plan, rng, "NORMAL", "SUCCESS", attempts,
                                  cursor + timedelta(milliseconds=rng.randint(300, 2500)))
    result["delivery_mode"] = "AUTOMATIC"
    result["delivery_status"] = "DELIVERED"
    add_receipt(plan, result, result["created_at"] + timedelta(seconds=rng.randint(1, 5)))
    plan.queue_state = "PROCESSING_COMPLETED"


def build_success_duplicates(plan: TaskPlan, rng: Rng, base_time: datetime) -> None:
    # Минимальный возраст 3 дня: намеренная повторная доставка (+1…72 ч) остаётся в прошлом.
    plan.created_at = base_time - timedelta(days=rng.randint(3, 20), hours=rng.randint(0, 23))
    sent = plan.created_at + timedelta(seconds=rng.randint(3, 90))
    plan.operations.append(make_operation(plan, 1, sent, "ACCEPTED", rng))
    plan.accepted_at = sent
    result = add_execution_result(plan, rng, "NORMAL", "SUCCESS", 1,
                                  sent + timedelta(milliseconds=rng.randint(300, 2500)))
    result["delivery_mode"] = "AUTOMATIC"
    result["delivery_status"] = "DELIVERED"
    first = add_receipt(plan, result, result["created_at"] + timedelta(seconds=rng.randint(1, 5)))
    # Намеренная повторная доставка той же копии владельцем (П12): тот же result_id.
    second_at = first.received_at + timedelta(hours=rng.randint(1, 72))
    result["manual_redelivery_at"] = second_at
    result["redelivery_preset"] = "NORMAL"
    add_receipt(plan, result, second_at + timedelta(seconds=rng.randint(1, 5)), duplicate=True)
    plan.queue_state = "PROCESSING_COMPLETED"


def build_failure_actual(plan: TaskPlan, rng: Rng, base_time: datetime, min_age_days: int = 0) -> None:
    plan.created_at = base_time - timedelta(days=rng.randint(min_age_days, 25), hours=rng.randint(0, 23))
    sent = plan.created_at + timedelta(seconds=rng.randint(3, 90))
    plan.operations.append(make_operation(plan, 1, sent, "ACCEPTED", rng))
    plan.accepted_at = sent
    result = add_execution_result(plan, rng, "EXECUTION_FAILURE", "FAILURE", 1,
                                  sent + timedelta(milliseconds=rng.randint(300, 2500)))
    result["delivery_mode"] = "AUTOMATIC"
    result["delivery_status"] = "DELIVERED"
    add_receipt(plan, result, result["created_at"] + timedelta(seconds=rng.randint(1, 5)))
    plan.queue_state = "PROCESSING_COMPLETED"


def build_corrected_failure(plan: TaskPlan, rng: Rng, base_time: datetime) -> None:
    # Успех получен, затем владелец создал исправленный FAILURE с более ранним
    # occurred_at; актуальным стал последний полученный исход (П12).
    build_success_simple(plan, rng, base_time, min_age_days=5)
    original = plan.emu_results[0]
    received_original = plan.receipts[-1]
    corrected_at = received_original.received_at + timedelta(hours=rng.randint(1, 96))
    corrected = add_corrected_result(
        plan, rng, "FAILURE",
        occurred_at=original["occurred_at"] - timedelta(hours=rng.randint(1, 48)),
        created_at=corrected_at)
    corrected["delivery_mode"] = "AUTOMATIC"
    corrected["delivery_status"] = "DELIVERED"
    add_receipt(plan, corrected, corrected_at + timedelta(seconds=rng.randint(1, 5)))
    plan.queue_state = "PROCESSING_COMPLETED"


def build_failure_then_success(plan: TaskPlan, rng: Rng, base_time: datetime) -> None:
    # Исполнение завершилось ошибкой, затем владелец создал исправленный SUCCESS.
    build_failure_actual(plan, rng, base_time, min_age_days=5)
    received_failure = plan.receipts[-1]
    corrected_at = received_failure.received_at + timedelta(hours=rng.randint(1, 96))
    corrected = add_corrected_result(
        plan, rng, "SUCCESS",
        occurred_at=received_failure.occurred_at + timedelta(hours=rng.randint(1, 48)),
        created_at=corrected_at)
    corrected["delivery_mode"] = "AUTOMATIC"
    corrected["delivery_status"] = "DELIVERED"
    add_receipt(plan, corrected, corrected_at + timedelta(seconds=rng.randint(1, 5)))
    plan.queue_state = "PROCESSING_COMPLETED"


def build_manually_closed_no_acceptance(plan: TaskPlan, rng: Rng, base_time: datetime) -> None:
    plan.created_at = base_time - timedelta(days=rng.randint(4, 28), hours=rng.randint(0, 20))
    attempts = rng.choice([0, 0, 1, 2])
    cursor = plan.created_at
    for attempt in range(1, attempts + 1):
        cursor += timedelta(seconds=rng.randint(60, 900))
        plan.operations.append(make_operation(plan, attempt, cursor, "TEMPORARY", rng))
        plan.emu_temp_failures += 1
    closed_at = cursor + timedelta(hours=rng.randint(1, 72))
    plan.closure = (rng.randint(0, len(LOAD_OPERATORS) - 1), rng.choice(CLOSE_REASONS), closed_at)
    plan.queue_state = "MANUALLY_CLOSED"
    plan.queue_last_error_class = "TEMPORARY" if attempts else None
    plan.queue_last_error_at = cursor if attempts else None
    plan.emu_status = "NOT_ACCEPTED" if attempts else None


def build_manually_closed_accepted(plan: TaskPlan, rng: Rng, base_time: datetime) -> None:
    # Приём под пресетом MANUAL_RESULT_DELIVERY, затем закрытие до доставки результата.
    plan.created_at = base_time - timedelta(days=rng.randint(5, 20), hours=rng.randint(0, 20))
    sent = plan.created_at + timedelta(seconds=rng.randint(3, 60))
    plan.operations.append(make_operation(plan, 1, sent, "ACCEPTED", rng))
    plan.accepted_at = sent
    result = add_execution_result(plan, rng, "MANUAL_RESULT_DELIVERY", "SUCCESS", 1,
                                  sent + timedelta(milliseconds=rng.randint(300, 2500)))
    result["delivery_mode"] = "MANUAL"
    result["delivery_status"] = "PENDING"
    closed_at = sent + timedelta(hours=rng.randint(1, 96))
    plan.closure = (rng.randint(0, len(LOAD_OPERATORS) - 1), rng.choice(CLOSE_REASONS), closed_at)
    plan.queue_state = "MANUALLY_CLOSED"
    plan.emu_status = "EXECUTION_SUCCEEDED"


def build_manually_closed_late_success(plan: TaskPlan, rng: Rng, base_time: datetime) -> None:
    # Закрытие без результата, затем владелец доставил поздний успешный результат (П11):
    # задание включается в отчёт с признаком ручного закрытия.
    plan.created_at = base_time - timedelta(days=rng.randint(8, 26), hours=rng.randint(0, 20))
    sent = plan.created_at + timedelta(seconds=rng.randint(3, 60))
    plan.operations.append(make_operation(plan, 1, sent, "ACCEPTED", rng))
    plan.accepted_at = sent
    result = add_execution_result(plan, rng, "MANUAL_RESULT_DELIVERY", "SUCCESS", 1,
                                  sent + timedelta(milliseconds=rng.randint(300, 2500)))
    result["delivery_mode"] = "MANUAL"
    result["delivery_status"] = "DELIVERED"
    closed_at = sent + timedelta(hours=rng.randint(1, 48))
    plan.closure = (rng.randint(0, len(LOAD_OPERATORS) - 1), rng.choice(CLOSE_REASONS), closed_at)
    released_at = closed_at + timedelta(hours=rng.randint(1, 96))
    result["manual_release_at"] = released_at
    add_receipt(plan, result, released_at + timedelta(seconds=rng.randint(1, 5)))
    plan.queue_state = "MANUALLY_CLOSED"


def build_manually_closed_after_failure(plan: TaskPlan, rng: Rng, base_time: datetime) -> None:
    build_failure_actual(plan, rng, base_time, min_age_days=5)
    received = plan.receipts[-1]
    closed_at = received.received_at + timedelta(hours=rng.randint(1, 96))
    plan.closure = (rng.randint(0, len(LOAD_OPERATORS) - 1), rng.choice(CLOSE_REASONS), closed_at)
    plan.queue_state = "MANUALLY_CLOSED"


CATEGORY_BUILDERS = {
    "pending_send": build_pending_send,
    "pending_retry": build_pending_retry,
    "pending_result": build_pending_result,
    "action_required": build_action_required,
    "action_required_origin": build_action_required,
    "corrected_copy_success": build_corrected_copy_success,
    "success_simple": build_success_simple,
    "success_after_retry": build_success_after_retry,
    "success_duplicates": build_success_duplicates,
    "failure_actual": build_failure_actual,
    "corrected_failure": build_corrected_failure,
    "failure_then_success": build_failure_then_success,
    "manually_closed_no_acceptance": build_manually_closed_no_acceptance,
    "manually_closed_accepted": build_manually_closed_accepted,
    "manually_closed_late_success": build_manually_closed_late_success,
    "manually_closed_after_failure": build_manually_closed_after_failure,
}


# ---------------------------------------------------------------------------
# Построение полного плана
# ---------------------------------------------------------------------------

def build_plans(seed: int, base_time: datetime) -> tuple:
    plans: list[TaskPlan] = []
    day = timedelta(days=1)
    minute = timedelta(minutes=1)

    for category, count in CATEGORIES:
        for _ in range(count):
            index = len(plans)
            rng = Rng(mix64(seed, DATASET_VERSION, index))
            plan = TaskPlan(
                index=index,
                category=category,
                business_task_id=det_uuid("v", DATASET_VERSION, "seed", seed, "task", index),
                initiator_index=index % len(LOAD_INITIATORS),
                title=rng.choice(TITLE_TEMPLATES).format(n=rng.randint(1000, 99999), m=rng.randint(1, 12)),
                description=rng.choice(DESCRIPTION_TEMPLATES),
                created_at=base_time - day * rng.randint(0, 29) - minute * rng.randint(0, 720),
            )
            plans.append(plan)

    origins = [p.index for p in plans if p.category == "action_required_origin"]
    copies = [p for p in plans if p.category == "corrected_copy_success"]
    for copy, origin in zip(copies, origins):
        copy.origin_index = origin

    for plan in plans:
        rng = Rng(mix64(seed, DATASET_VERSION, plan.index, 0xA5))
        CATEGORY_BUILDERS[plan.category](plan, rng, base_time)

    inbound = _build_inbound_scenarios(plans, seed, base_time)
    _assign_planned_sequences(plans)
    _sync_receipt_external_seq(plans)
    _assign_global_receipt_order(plans)
    return plans, inbound


def _build_inbound_scenarios(plans: list, seed: int, base_time: datetime) -> list:
    """Реестр входящих ошибок callback: все классы, resolve и reprocess."""
    hosts = [p for p in plans if p.category == "success_duplicates"][:4]
    scenarios = []
    classes = (["MALFORMED_PAYLOAD"] * 6 + ["UNKNOWN_BUSINESS_TASK"] * 6
               + ["UNAUTHENTICATED"] * 6 + ["TEMPORARILY_UNPROCESSABLE"] * 6)
    for i, error_class in enumerate(classes):
        public_id = det_uuid("v", DATASET_VERSION, "seed", seed, "inbound-error", i)
        received_at = base_time - timedelta(minutes=40 + i * 12)
        known = hosts[i % len(hosts)] if error_class != "UNKNOWN_BUSINESS_TASK" else None
        resolved = i % 2 == 1
        scenario = InboundScenario(
            public_id=public_id, error_class=error_class,
            auth_passed=error_class != "UNAUTHENTICATED",
            received_at=received_at,
            known_index=known.index if known else None,
            resolved=resolved,
        )
        if resolved:
            scenario.resolved_by = i % len(LOAD_OPERATORS)
            scenario.resolved_at = received_at + timedelta(minutes=15 + (i % 4) * 4)
            reprocessable = error_class in ("MALFORMED_PAYLOAD", "TEMPORARILY_UNPROCESSABLE") and known
            if reprocessable:
                scenario.attempt_outcome = "SUCCESS"
                scenario.resolve_reason = "Повторная обработка выполнена успешно"
                scenario.action_key = det_uuid("v", DATASET_VERSION, "seed", seed, "error-key", i)
                known_result = known.receipts[0]
                receipt = ResultReceipt(
                    result_key=known_result.result_key,
                    result_id=known_result.result_id,
                    origin=known_result.origin,
                    outcome=known_result.outcome,
                    occurred_at=known_result.occurred_at,
                    received_at=scenario.resolved_at - timedelta(minutes=1),
                    correlation_id=known_result.correlation_id,
                    operation_attempt=known_result.operation_attempt,
                    duplicate=True,
                    external_seq=known_result.external_seq,
                )
                known.receipts.append(receipt)
                scenario.reprocess_receipt = receipt
            else:
                scenario.resolve_reason = "Сообщение признано неактуальным и закрыто вручную"
                scenario.action_key = det_uuid("v", DATASET_VERSION, "seed", seed, "error-key", i)
        scenarios.append(scenario)
    return scenarios


def _assign_planned_sequences(plans: list) -> None:
    """Плановый seq результата = порядок вставки (identity на чистой БД)."""
    seq = 0
    for plan in plans:
        for result in plan.emu_results:
            seq += 1
            result["planned_seq"] = seq


def _sync_receipt_external_seq(plans: list) -> None:
    """external_seq каждого получения = плановый seq соответствующего результата."""
    for plan in plans:
        seq_by_key = {r["key"]: r["planned_seq"] for r in plan.emu_results}
        for receipt in plan.receipts:
            if receipt.result_key in seq_by_key:
                receipt.external_seq = seq_by_key[receipt.result_key]


def _assign_global_receipt_order(plans: list) -> None:
    """receive_sequence в порядке received_at (монотонность журнала получений)."""
    all_receipts = []
    for plan in plans:
        for receipt in plan.receipts:
            all_receipts.append((receipt.received_at, plan.index, receipt))
    all_receipts.sort(key=lambda item: (item[0], item[1]))
    for sequence, (_, _, receipt) in enumerate(all_receipts, start=1):
        receipt.receive_sequence = sequence


# ---------------------------------------------------------------------------
# Эмиссия SQL
# ---------------------------------------------------------------------------

class SqlWriter:
    def __init__(self):
        self.parts: list[str] = []

    def line(self, text: str = "") -> None:
        self.parts.append(text)

    def insert_rows(self, table: str, columns: list, rows: list, on_conflict: str, chunk: int = 400) -> None:
        if not rows:
            return
        colnames = ", ".join(columns)
        for start in range(0, len(rows), chunk):
            batch = rows[start:start + chunk]
            values = ",\n    ".join("(" + ", ".join(sql_literal(v) for v in row) + ")" for row in batch)
            self.line(f"INSERT INTO {table} ({colnames}) VALUES")
            self.line("    " + values)
            self.line(f"ON CONFLICT {on_conflict};")
            self.line()

    def text(self) -> str:
        return "\n".join(self.parts) + "\n"


def request_payload(plan: TaskPlan, operation: OperationPlan) -> str:
    return ('{"businessTaskId":"' + str(plan.business_task_id)
            + '","operationId":"' + str(operation.operation_id)
            + '","title":' + json.dumps(plan.title, ensure_ascii=False)
            + ',"description":' + json.dumps(plan.description, ensure_ascii=False)
            + ',"correlationId":"' + str(operation.correlation_id) + '"}')


def accepted_response(plan: TaskPlan, operation: OperationPlan) -> str:
    return ('{"businessTaskId":"%s","operationId":"%s","status":"ACCEPTED"}'
            % (plan.business_task_id, operation.operation_id))


def error_response(status: int, code: str, message: str, at: datetime) -> str:
    return json.dumps({"timestamp": fmt_ts(at), "status": status, "code": code,
                       "message": message}, ensure_ascii=False)


def preset_for_operation(plan: TaskPlan, operation: OperationPlan) -> str:
    if operation.emu_outcome == "TEMPORARY_ERROR":
        return "UNAVAILABLE"
    if operation.emu_outcome == "PERMANENT_REJECTION":
        return "PERMANENT_CONTENT_REJECTION"
    for result in plan.emu_results:
        if result["origin_attempt"] == operation.attempt_no:
            return result["preset"]
    return "NORMAL"


def emit_main_sql(plans: list, inbound: list, seed: int, base_time: datetime,
                  max_external_seq: int) -> str:
    w = SqlWriter()
    w.line("-- Демонстрационный датасет основной БД Secreate (WP-07-01).")
    w.line(f"-- datasetVersion={DATASET_VERSION} seed={seed} tasks={len(plans)}.")
    w.line("-- Сгенерировано demo_generator.py; повторное применение идемпотентно.")
    w.line("BEGIN;")
    w.line()

    task_rows = []
    key_rows = []
    queue_rows = []
    op_rows = []
    receipt_rows = []
    closure_rows = []
    action_key_rows = []

    for plan in plans:
        initiator = LOAD_INITIATORS[plan.initiator_index]
        task_rows.append((
            plan.business_task_id, initiator[1], plan.title, plan.description,
            plans[plan.origin_index].business_task_id if plan.origin_index is not None else None,
            plan.accepted_at, plan.created_at,
        ))
        if plan.origin_index is not None:
            request_body = json.dumps(
                {"title": plan.title, "description": plan.description,
                 "originBusinessTaskId": str(plans[plan.origin_index].business_task_id)},
                ensure_ascii=False, separators=(",", ":"))
        else:
            request_body = json.dumps({"title": plan.title, "description": plan.description},
                                      ensure_ascii=False, separators=(",", ":"))
        key_rows.append((
            initiator[1],
            str(det_uuid("v", DATASET_VERSION, "task", plan.index, "creation-key")),
            hashlib.sha256(request_body.encode("utf-8")).hexdigest(),
            plan.business_task_id, plan.created_at,
        ))
        queue_rows.append((
            plan.business_task_id, plan.queue_state, plan.queue_next_attempt,
            len(plan.operations), plan.queue_last_error_class, plan.queue_last_error_at,
            plan.closure[2] if plan.closure else (
                plan.operations[-1].sent_at if plan.operations else plan.created_at),
        ))
        for operation in plan.operations:
            response_payload = None
            if operation.outcome == "ACCEPTED":
                response_payload = accepted_response(plan, operation)
            elif operation.emu_outcome == "TEMPORARY_ERROR":
                response_payload = error_response(
                    503, operation.emu_error_code, operation.emu_error_message, operation.sent_at)
            elif operation.emu_outcome == "PERMANENT_REJECTION":
                response_payload = error_response(
                    422, operation.emu_error_code, operation.emu_error_message, operation.sent_at)
            op_rows.append((
                operation.operation_id, plan.business_task_id, operation.attempt_no,
                operation.trigger,
                LOAD_OPERATORS[operation.operator_index][1] if operation.operator_index is not None else None,
                operation.sent_at, request_payload(plan, operation),
                "ACCEPTED" if operation.outcome == "ACCEPTED" else operation.response_status,
                response_payload, operation.error_class, operation.error_detail,
                operation.duration_ms, operation.correlation_id,
            ))
        for receipt in plan.receipts:
            success = receipt.outcome == "SUCCESS"
            payload = '{"processed":true}' if success else None
            error_message = None if success else "Бизнес-исполнение задания завершилось ошибкой"
            operation_id = (plan.operations[receipt.operation_attempt - 1].operation_id
                            if receipt.operation_attempt is not None else None)
            receipt_rows.append((
                receipt.result_id, plan.business_task_id, operation_id, receipt.origin,
                receipt.external_seq, receipt.outcome, payload, error_message,
                receipt.occurred_at, receipt.received_at, receipt.receive_sequence,
                "CALLBACK", receipt.correlation_id, None,
            ))
        if plan.closure:
            operator = LOAD_OPERATORS[plan.closure[0]]
            reason = plan.closure[1]
            closure_rows.append((
                plan.business_task_id, reason, " ".join(reason.lower().split()),
                operator[1], plan.closure[2],
            ))
            close_body = json.dumps({"reason": reason}, ensure_ascii=False, separators=(",", ":"))
            action_key_rows.append((
                operator[1], "MANUAL_CLOSE", plan.business_task_id, None,
                str(det_uuid("v", DATASET_VERSION, "task", plan.index, "action-key", "close")),
                hashlib.sha256(close_body.encode("utf-8")).hexdigest(),
                json.dumps({"exchangeState": "MANUALLY_CLOSED"}, separators=(",", ":")),
                plan.closure[2],
            ))
        if plan.manual_retry_key is not None:
            retry_op = next(op for op in plan.operations if op.trigger == "MANUAL_RETRY")
            action_key_rows.append((
                LOAD_OPERATORS[retry_op.operator_index][1], "RETRY", plan.business_task_id, None,
                str(plan.manual_retry_key), hashlib.sha256(b"{}").hexdigest(),
                json.dumps({"exchangeState": "PENDING_SEND"}, separators=(",", ":")),
                retry_op.sent_at,
            ))

    for scenario in inbound:
        if not scenario.resolved:
            continue
        error_ref = (f"(SELECT id FROM inbound_errors WHERE public_id = {sql_literal(str(scenario.public_id))})")
        action = "INBOUND_ERROR_REPROCESS" if scenario.attempt_outcome else "INBOUND_ERROR_RESOLVE"
        body = json.dumps({"reason": scenario.resolve_reason}, ensure_ascii=False,
                          separators=(",", ":")) if not scenario.attempt_outcome else "{}"
        action_key_rows.append((
            LOAD_OPERATORS[scenario.resolved_by][1], action, None,
            f"(SELECT id FROM inbound_errors WHERE public_id = {sql_literal(str(scenario.public_id))})",
            str(scenario.action_key), hashlib.sha256(body.encode("utf-8")).hexdigest(),
            json.dumps({"status": "RESOLVED"}, separators=(",", ":")),
            scenario.resolved_at,
        ))

    w.insert_rows("tasks",
                  ["business_task_id", "initiator_id", "title", "description",
                   "origin_business_task_id", "accepted_at", "created_at"],
                  task_rows, "(business_task_id) DO NOTHING")
    w.insert_rows("creation_keys",
                  ["initiator_id", "idempotency_key", "request_hash", "business_task_id", "created_at"],
                  key_rows, "(initiator_id, idempotency_key) DO NOTHING")
    w.insert_rows("delivery_queue",
                  ["business_task_id", "exchange_state", "next_attempt_at", "attempt_count",
                   "last_error_class", "last_error_at", "updated_at"],
                  queue_rows, "(business_task_id) DO NOTHING")
    w.insert_rows("delivery_operations",
                  ["operation_id", "business_task_id", "attempt_no", "trigger", "operator_id",
                   "sent_at", "request_payload", "response_status", "response_payload",
                   "error_class", "error_detail", "duration_ms", "correlation_id"],
                  op_rows, "(operation_id) DO NOTHING", chunk=200)
    w.insert_rows("received_results",
                  ["result_id", "business_task_id", "operation_id", "result_origin", "external_seq",
                   "outcome", "payload", "error_message", "occurred_at", "received_at",
                   "receive_sequence", "source", "correlation_id", "reconciliation_run_id"],
                  receipt_rows, "(receive_sequence) DO NOTHING", chunk=200)
    w.insert_rows("manual_closures",
                  ["business_task_id", "reason", "reason_norm", "closed_by", "closed_at"],
                  closure_rows, "(business_task_id) DO NOTHING")

    # inbound_errors — до action_keys и истории, которые на них ссылаются.
    _emit_inbound_error_rows(w, inbound, seed)

    # action_keys: уникальный индекс — выражение с COALESCE, поэтому guard через NOT EXISTS.
    for actor, action, subject_task, subject_error, key, req_hash, result_ref, created in action_key_rows:
        task_ref = sql_literal(subject_task)
        error_ref = subject_error if isinstance(subject_error, str) and subject_error.startswith("(") \
            else sql_literal(subject_error)
        w.line(
            "INSERT INTO action_keys (actor_id, action, subject_task_id, subject_error_id,"
            " idempotency_key, request_hash, result_ref, created_at)"
            f" SELECT {sql_literal(actor)}, {sql_literal(action)}, {task_ref}, {error_ref},"
            f" {sql_literal(key)}, {sql_literal(req_hash)}, {json_literal(result_ref)}, {sql_literal(created)}"
            " WHERE NOT EXISTS (SELECT 1 FROM action_keys ak"
            f" WHERE ak.actor_id = {sql_literal(actor)} AND ak.action = {sql_literal(action)}"
            f" AND ak.idempotency_key = {sql_literal(key)}"
            f" AND COALESCE(ak.subject_task_id, '00000000-0000-0000-0000-000000000000'::uuid)"
            f" = COALESCE({task_ref}, '00000000-0000-0000-0000-000000000000'::uuid)"
            f" AND COALESCE(ak.subject_error_id, 0::bigint) = COALESCE({error_ref}, 0::bigint));")
    w.line()

    # Попытки повторной обработки ошибок ссылаются на action_keys.
    _emit_inbound_error_attempts(w, inbound)

    # Указатели актуальности: монотонный UPDATE по receive_sequence.
    for plan in plans:
        if not plan.receipts:
            continue
        seq = max(r.receive_sequence for r in plan.receipts)
        task = sql_literal(plan.business_task_id)
        w.line(
            "UPDATE tasks t SET latest_received_result_id = (SELECT rr.id FROM received_results rr"
            f" WHERE rr.business_task_id = {task} AND rr.receive_sequence = {seq})"
            f" WHERE t.business_task_id = {task}"
            " AND (t.latest_received_result_id IS NULL OR"
            " (SELECT rr2.receive_sequence FROM received_results rr2"
            " WHERE rr2.id = t.latest_received_result_id) < " + str(seq) + ");")
    w.line()

    _emit_reconciliation(w, seed, base_time, max_external_seq)
    _emit_history(w, plans, inbound)

    w.line("COMMIT;")
    return w.text()


def _inbound_payload(scenario: InboundScenario, seed: int) -> str:
    known_task = None
    if scenario.known_index is not None:
        known_task = str(det_uuid("v", DATASET_VERSION, "seed", seed, "task", scenario.known_index))
    if scenario.error_class == "MALFORMED_PAYLOAD":
        return {"body": "{broken-json", "note": "структура сообщения повреждена при передаче"}
    if scenario.error_class == "UNKNOWN_BUSINESS_TASK":
        return {"businessTaskId": str(det_uuid("v", DATASET_VERSION, "seed", seed,
                                               "unknown-task", scenario.public_id.int % 97)),
                "resultId": str(det_uuid("v", DATASET_VERSION, "seed", seed,
                                         "unknown-result", scenario.public_id.int % 89)),
                "outcome": "SUCCESS"}
    if scenario.error_class == "UNAUTHENTICATED":
        return {"businessTaskId": known_task, "note": "сервисный токен отсутствовал или неверен"}
    return {"businessTaskId": known_task,
            "resultId": str(det_uuid("v", DATASET_VERSION, "seed", seed,
                                     "unprocessed-result", scenario.public_id.int % 83)),
            "outcome": "SUCCESS", "note": "обработчик временно не смог принять сообщение"}


def _emit_inbound_error_rows(w: SqlWriter, inbound: list, seed: int) -> None:
    diagnostics = {
        "MALFORMED_PAYLOAD": "Сообщение не распознано: повреждённая JSON-структура",
        "UNKNOWN_BUSINESS_TASK": "Сообщение ссылается на неизвестное задание внешнего контура",
        "UNAUTHENTICATED": "Сообщение не прошло техническую аутентификацию",
        "TEMPORARILY_UNPROCESSABLE": "Сообщение временно не может быть обработано",
    }
    for scenario in inbound:
        known_id = None
        if scenario.known_index is not None:
            known_id = det_uuid("v", DATASET_VERSION, "seed", seed, "task", scenario.known_index)
        payload = _inbound_payload(scenario, seed)
        linked = None
        if scenario.resolved and scenario.known_index is not None and scenario.attempt_outcome:
            linked = known_id
        resolved_by = (LOAD_OPERATORS[scenario.resolved_by][1] if scenario.resolved else None)
        w.line(
            "INSERT INTO inbound_errors (received_at, business_task_id, operation_id, result_id,"
            " error_class, diagnostic, sanitized_payload, auth_passed, status, linked_business_task_id,"
            " resolved_by, resolved_at, resolve_reason, resolve_reason_norm, public_id)"
            f" SELECT {sql_literal(scenario.received_at)}, {sql_literal(str(known_id)) if known_id else 'NULL'},"
            " NULL, NULL,"
            f" {sql_literal(scenario.error_class)}, {sql_literal(diagnostics[scenario.error_class])},"
            f" {json_literal(json.dumps(payload, ensure_ascii=False))},"
            f" {sql_literal(scenario.auth_passed)},"
            f" {'\'RESOLVED\'' if scenario.resolved else '\'OPEN\''},"
            f" {sql_literal(str(linked)) if linked else 'NULL'},"
            f" {sql_literal(resolved_by)}, {sql_literal(scenario.resolved_at)},"
            f" {sql_literal(scenario.resolve_reason)},"
            f" {sql_literal(' '.join(scenario.resolve_reason.lower().split()) if scenario.resolve_reason else None)},"
            f" {sql_literal(str(scenario.public_id))}"
            f" WHERE NOT EXISTS (SELECT 1 FROM inbound_errors e"
            f" WHERE e.public_id = {sql_literal(str(scenario.public_id))});")
    w.line()


def _emit_inbound_error_attempts(w: SqlWriter, inbound: list) -> None:
    """Попытки повторной обработки (только успешные reprocess)."""
    for scenario in inbound:
        if not scenario.attempt_outcome:
            continue
        error_ref = (f"(SELECT id FROM inbound_errors WHERE public_id = {sql_literal(str(scenario.public_id))})")
        key_ref = (f"(SELECT id FROM action_keys WHERE idempotency_key = {sql_literal(str(scenario.action_key))})")
        w.line(
            "INSERT INTO inbound_error_attempts (inbound_error_id, attempt_no, attempted_at,"
            " actor_id, action_key_id, outcome, diagnostic)"
            f" SELECT {error_ref}, 1, {sql_literal(scenario.resolved_at)},"
            f" {sql_literal(LOAD_OPERATORS[scenario.resolved_by][1])}, {key_ref}, 'SUCCESS',"
            " 'Сообщение обработано повторно, результат принят'"
            f" WHERE NOT EXISTS (SELECT 1 FROM inbound_error_attempts a WHERE a.inbound_error_id = {error_ref});")
    w.line()


def _emit_reconciliation(w: SqlWriter, seed: int, base_time: datetime, max_external_seq: int) -> None:
    """Периодические запуски сверки без новых записей и монотонный курсор."""
    for i, hours_back in enumerate((26, 9, 2)):
        run_id = det_uuid("v", DATASET_VERSION, "seed", seed, "reconciliation-run", i)
        started = base_time - timedelta(hours=hours_back)
        w.line(
            "INSERT INTO reconciliation_runs (run_id, mode, operator_id, started_at, finished_at,"
            " status, cursor_before, cursor_after, new_cursor, fetched_count, inserted_count,"
            " duplicate_count, finding_count)"
            f" SELECT {sql_literal(str(run_id))}, 'SCHEDULED', NULL, {sql_literal(started)},"
            f" {sql_literal(started + timedelta(seconds=1))}, 'COMPLETED',"
            f" {max_external_seq}, {max_external_seq}, {max_external_seq}, 0, 0, 0, 0"
            f" WHERE NOT EXISTS (SELECT 1 FROM reconciliation_runs r WHERE r.run_id = {sql_literal(str(run_id))});")
    w.line(
        "INSERT INTO reconciliation_cursor (id, last_external_seq, updated_at)"
        f" VALUES (1, {max_external_seq}, {sql_literal(base_time)})"
        " ON CONFLICT (id) DO UPDATE SET"
        " last_external_seq = GREATEST(reconciliation_cursor.last_external_seq, EXCLUDED.last_external_seq),"
        " updated_at = GREATEST(reconciliation_cursor.updated_at, EXCLUDED.updated_at);")
    # Явные receive_sequence заняли значения последовательности: сдвигаем её,
    # чтобы живые callback/сверка после seed не получили коллизии уникальности.
    w.line(
        "SELECT pg_catalog.setval('received_results_receive_sequence_seq',"
        " (SELECT max(receive_sequence) FROM received_results), true);")
    w.line()


def _emit_history(w: SqlWriter, plans: list, inbound: list) -> None:
    """История задания одним INSERT: guard NOT EXISTS срабатывает один раз."""
    error_events = {}
    for scenario in inbound:
        if scenario.resolved and scenario.known_index is not None:
            error_events.setdefault(scenario.known_index, []).append(scenario)

    for plan in plans:
        events = []  # (occurred_at, priority, event_type, actor_kind, actor_id, reason, op_attempt, recv_seq, detail)
        created = plan.created_at
        events.append((created, 0, "TASK_CREATED", "USER", LOAD_INITIATORS[plan.initiator_index][1],
                       None, None, None, None, None))
        events.append((created, 1, "QUEUED", "SYSTEM", None, None, None, None, None, None))
        for operation in plan.operations:
            finished = operation.sent_at + timedelta(milliseconds=operation.duration_ms)
            events.append((operation.sent_at, 1, "OPERATION_SENT", "SYSTEM", None, None,
                           operation.attempt_no, None, None, None))
            if operation.trigger == "MANUAL_RETRY":
                events.append((operation.sent_at - timedelta(seconds=1), 0, "RETRY_REQUESTED", "USER",
                               LOAD_OPERATORS[operation.operator_index][1],
                               "Ручной повтор оператором интеграции", None, None, None, None))
            if operation.outcome == "ACCEPTED":
                events.append((finished, 2, "ACCEPTED", "SYSTEM", None, None, operation.attempt_no, None, None, None))
            elif operation.outcome == "PERMANENT":
                events.append((finished, 2, "PERMANENT_FAILURE", "SYSTEM", None, None,
                               operation.attempt_no, None, None,
                               json.dumps({"errorClass": operation.error_class}, separators=(",", ":"))))
            else:
                events.append((finished, 2, "TEMPORARY_FAILURE", "SYSTEM", None, None,
                               operation.attempt_no, None, None,
                               json.dumps({"errorClass": operation.error_class}, separators=(",", ":"))))
        if plan.closure:
            events.append((plan.closure[2], 1, "MANUALLY_CLOSED", "USER",
                           LOAD_OPERATORS[plan.closure[0]][1], plan.closure[1], None, None, None, None))
        for receipt in plan.receipts:
            events.append((receipt.received_at, 1, "RESULT_RECEIVED", "SYSTEM", None, None,
                           receipt.operation_attempt, receipt.receive_sequence, None, None))
        for scenario in error_events.get(plan.index, []):
            events.append((scenario.resolved_at, 3, "ERROR_RESOLVED", "USER",
                           LOAD_OPERATORS[scenario.resolved_by][1], scenario.resolve_reason,
                           None, None, str(scenario.public_id), None))
        events.sort(key=lambda e: (e[0], e[1]))

        task = sql_literal(plan.business_task_id)
        rows = []
        for position, (occurred, _prio, event_type, actor_kind, actor_id, reason,
                       op_attempt, recv_seq, error_public_id, detail) in enumerate(events):
            rows.append("(" + ", ".join([
                str(position),
                sql_literal(event_type),
                sql_literal(occurred),
                sql_literal(actor_kind),
                "NULL" if actor_id is None else f"{sql_literal(actor_id)}::uuid",
                sql_literal(reason),
                "NULL" if op_attempt is None else str(op_attempt),
                "NULL" if recv_seq is None else str(recv_seq),
                sql_literal(error_public_id) if error_public_id else "NULL",
                json_literal(detail) if detail else "NULL",
            ]) + ")")
        values = ",\n            ".join(rows)
        w.line(
            "INSERT INTO task_history (business_task_id, event_type, occurred_at, actor_kind,"
            " actor_id, reason, operation_id, received_result_id, inbound_error_id, run_id, detail)"
            f" SELECT {task}, v.event_type, v.occurred_at::timestamptz, v.actor_kind,"
            " v.actor_id::uuid, v.reason,"
            " CASE WHEN v.op_attempt IS NULL THEN NULL ELSE"
            " (SELECT o.operation_id FROM delivery_operations o"
            f" WHERE o.business_task_id = {task} AND o.attempt_no = v.op_attempt::integer) END,"
            " CASE WHEN v.recv_seq IS NULL THEN NULL ELSE"
            " (SELECT rr.id FROM received_results rr"
            f" WHERE rr.business_task_id = {task} AND rr.receive_sequence = v.recv_seq::bigint) END,"
            " CASE WHEN v.error_public_id IS NULL THEN NULL ELSE"
            " (SELECT e.id FROM inbound_errors e WHERE e.public_id = v.error_public_id::uuid) END,"
            " NULL, v.detail::jsonb"
            " FROM (VALUES"
            f"            {values}"
            ") AS v(position, event_type, occurred_at, actor_kind, actor_id, reason,"
            "        op_attempt, recv_seq, error_public_id, detail)"
            f" WHERE NOT EXISTS (SELECT 1 FROM task_history h WHERE h.business_task_id = {task});")
    w.line()


# ---------------------------------------------------------------------------
# Эмулятор
# ---------------------------------------------------------------------------

def emit_emulator_sql(plans: list, seed: int, base_time: datetime) -> str:
    w = SqlWriter()
    w.line("-- Демонстрационный датасет БД эмулятора Secreate (WP-07-01).")
    w.line(f"-- datasetVersion={DATASET_VERSION} seed={seed}.")
    w.line("BEGIN;")
    w.line()

    owner_ref = "(SELECT id FROM owner_account WHERE login = 'owner')"

    for plan in plans:
        if plan.emu_status is None:
            continue
        w.line(
            "INSERT INTO external_task (business_task_id, title, description, created_at, status,"
            " temporary_failure_count)"
            f" SELECT {sql_literal(plan.business_task_id)}, {sql_literal(plan.title)},"
            f" {sql_literal(plan.description)}, {sql_literal(plan.created_at)},"
            f" {sql_literal(plan.emu_status)}, {sql_literal(plan.emu_temp_failures)}"
            " WHERE NOT EXISTS (SELECT 1 FROM external_task t"
            f" WHERE t.business_task_id = {sql_literal(plan.business_task_id)});")
    w.line()

    for plan in plans:
        task_ref = f"(SELECT id FROM external_task WHERE business_task_id = {sql_literal(plan.business_task_id)})"
        for operation in plan.operations:
            w.line(
                "INSERT INTO incoming_operation (operation_id, task_id, received_at, outcome, error_code,"
                " error_message, sync_response_lost, active_preset, request_payload, correlation_id)"
                f" SELECT {sql_literal(operation.operation_id)}, {task_ref}, {sql_literal(operation.sent_at)},"
                f" {sql_literal(operation.emu_outcome)}, {sql_literal(operation.emu_error_code)},"
                f" {sql_literal(operation.emu_error_message)}, {sql_literal(operation.sync_response_lost)},"
                f" {sql_literal(preset_for_operation(plan, operation))},"
                f" {json_literal(request_payload(plan, operation))},"
                f" {sql_literal(operation.correlation_id)}"
                " WHERE NOT EXISTS (SELECT 1 FROM incoming_operation o"
                f" WHERE o.operation_id = {sql_literal(operation.operation_id)});")
    w.line()

    for plan in plans:
        if not plan.emu_execution:
            continue
        outcome, started, completed, trigger_attempt = plan.emu_execution
        task_ref = f"(SELECT id FROM external_task WHERE business_task_id = {sql_literal(plan.business_task_id)})"
        op_id = plan.operations[trigger_attempt - 1].operation_id
        op_ref = f"(SELECT id FROM incoming_operation WHERE operation_id = {sql_literal(op_id)})"
        w.line(
            "INSERT INTO execution (task_id, trigger_operation_id, started_at, completed_at, outcome,"
            " failure_reason)"
            f" SELECT {task_ref}, {op_ref}, {sql_literal(started)}, {sql_literal(completed)},"
            f" {sql_literal(outcome)},"
            f" {sql_literal(None if outcome == 'SUCCESS' else 'Бизнес-исполнение задания завершилось ошибкой')}"
            f" WHERE NOT EXISTS (SELECT 1 FROM execution e WHERE e.task_id = {task_ref});")
    w.line()

    # result: seq (identity) назначает БД в порядке вставки; плановый seq
    # совпадает с фактическим на чистой БД (проверяется verify).
    for plan in plans:
        task_ref = f"(SELECT id FROM external_task WHERE business_task_id = {sql_literal(plan.business_task_id)})"
        for result in plan.emu_results:
            if result["origin_attempt"] is not None:
                op_id = plan.operations[result["origin_attempt"] - 1].operation_id
                origin_ref = f"(SELECT id FROM incoming_operation WHERE operation_id = {sql_literal(op_id)})"
            else:
                origin_ref = "NULL"
            w.line(
                "INSERT INTO result (result_id, task_id, origin_operation_id, source, outcome, payload,"
                " error_message, occurred_at, created_at, created_under_preset, correlation_id,"
                " delivery_mode, delivery_status, scheduled_delivery_at, created_by_owner_account_id)"
                f" SELECT {sql_literal(result['result_id'])}, {task_ref}, {origin_ref},"
                f" {sql_literal(result['origin'])}, {sql_literal(result['outcome'])},"
                f" {json_literal('{\"processed\":true}') if result['outcome'] == 'SUCCESS' else 'NULL'},"
                f" {sql_literal(None if result['outcome'] == 'SUCCESS' else 'Бизнес-исполнение задания завершилось ошибкой')},"
                f" {sql_literal(result['occurred_at'])}, {sql_literal(result['created_at'])},"
                f" {sql_literal(result['preset'])}, {sql_literal(result['correlation_id'])},"
                f" {sql_literal(result['delivery_mode'])}, {sql_literal(result['delivery_status'])},"
                f" {sql_literal(result.get('scheduled_delivery_at'))},"
                f" {owner_ref if result['corrected'] else 'NULL'}"
                f" WHERE NOT EXISTS (SELECT 1 FROM result r"
                f" WHERE r.result_id = {sql_literal(result['result_id'])});")
    w.line()

    for plan in plans:
        if not plan.emu_results:
            continue
        task_ref = f"(SELECT id FROM external_task WHERE business_task_id = {sql_literal(plan.business_task_id)})"
        seeded_ids = ", ".join(sql_literal(result["result_id"]) for result in plan.emu_results)
        seeded_max = f"(SELECT max(seq) FROM result WHERE task_id = {task_ref} AND result_id IN ({seeded_ids}))"
        # Монотонный guard (WP-07-F1): повторный seed не откатывает живое состояние.
        # Указатель/статус обновляются, только если live latest_result_seq отсутствует
        # или не новее seeded max; более новый live результат при повторном seed
        # никогда не перезаписывается.
        w.line(
            "UPDATE external_task SET latest_result_seq = " + seeded_max + ","
            f" status = {sql_literal(plan.emu_status)}"
            f" WHERE id = {task_ref}"
            f" AND (latest_result_seq IS NULL OR latest_result_seq <= {seeded_max});")
    w.line()

    _emit_deliveries(w, plans, owner_ref)
    _emit_emulator_audit(w, seed, base_time, owner_ref, plans)
    _emit_emulator_keys(w, plans, owner_ref)

    w.line("COMMIT;")
    return w.text()


def delivery_batches(plans: list):
    """Команды доставки: автоматические (батчи до 100) и ручные (до 20, границы по пресету)."""
    automatic, manual = [], []
    for plan in plans:
        for result in plan.emu_results:
            if result["delivery_status"] != "DELIVERED":
                continue
            if "manual_release_at" in result:
                # Результат ждал ручной доставки: автоматической попытки не было.
                manual.append((plan, result, result["manual_release_at"], "MANUAL_RESULT_DELIVERY"))
                continue
            # Начальная автоматическая доставка диспетчером.
            automatic.append((plan, result))
            if "manual_redelivery_at" in result:
                # Плюс намеренная повторная доставка той же копии владельцем (П12).
                manual.append((plan, result, result["manual_redelivery_at"],
                               result.get("redelivery_preset", "NORMAL")))
    auto_batches = [automatic[i:i + 100] for i in range(0, len(automatic), 100)]
    man_batches = []
    current, current_preset = [], None
    for entry in manual:
        if current and (entry[3] != current_preset or len(current) >= 20):
            man_batches.append(current)
            current = []
        current_preset = entry[3]
        current.append(entry)
    if current:
        man_batches.append(current)
    return automatic, manual, auto_batches, man_batches


def _emit_deliveries(w: SqlWriter, plans: list, owner_ref: str) -> None:
    """Команды доставки и попытки для доставленных результатов."""
    _automatic, _manual, auto_batches, man_batches = delivery_batches(plans)

    def emit_command(kind, batch, created, preset):
        rows = [r for _, r, *_rest in batch]
        ids_json = json.dumps([str(r["result_id"]) for r in rows], separators=(",", ":"))
        owner = "NULL" if kind == "AUTOMATIC" else owner_ref
        w.line(
            "INSERT INTO delivery_command (kind, ordered_result_ids, created_at,"
            " created_by_owner_account_id, preset_at_command)"
            f" SELECT {sql_literal(kind)}, {json_literal(ids_json)}, {sql_literal(created)}, {owner},"
            f" {sql_literal(preset)}"
            " WHERE NOT EXISTS (SELECT 1 FROM delivery_command c"
            f" WHERE c.kind = {sql_literal(kind)} AND c.created_at = {sql_literal(created)}"
            f" AND c.ordered_result_ids = {json_literal(ids_json)});")
        return ids_json

    # Автоматические команды: диспетчер батчит до 100 результатов за цикл.
    for batch in auto_batches:
        created = max(r["created_at"] for _, r in batch) + timedelta(seconds=1)
        ids_json = emit_command("AUTOMATIC", batch, created, "NORMAL")
        for position, (plan, result) in enumerate(batch):
            _emit_attempt(w, "AUTOMATIC", created, ids_json, position, result,
                          started=created + timedelta(milliseconds=position * 3))
    w.line()

    # Ручные команды владельца: релизы и намеренные повторные доставки.
    for batch in man_batches:
        created = max(released for _, _, released, _p in batch)
        ids_json = emit_command("MANUAL", batch, created, batch[0][3])
        for position, (plan, result, released, _p) in enumerate(batch):
            _emit_attempt(w, "MANUAL", created, ids_json, position, result,
                          started=created + timedelta(milliseconds=position * 3))
    w.line()


def _emit_attempt(w: SqlWriter, kind: str, command_created: datetime, ids_json: str,
                  position: int, result: dict, started: datetime) -> None:
    finished = started + timedelta(milliseconds=40 + (position * 7) % 160)
    result_seq = f"(SELECT seq FROM result WHERE result_id = {sql_literal(result['result_id'])})"
    command_id = (
        "SELECT id FROM delivery_command"
        f" WHERE kind = {sql_literal(kind)} AND created_at = {sql_literal(command_created)}"
        f" AND ordered_result_ids = {json_literal(ids_json)} LIMIT 1")
    w.line(
        "INSERT INTO delivery_attempt (delivery_command_id, position_in_command, result_seq, status,"
        " started_at, finished_at, http_status, error_message, correlation_id)"
        f" SELECT ({command_id}), {position}, {result_seq}, 'SUCCESS', {sql_literal(started)},"
        f" {sql_literal(finished)}, 200, NULL, {sql_literal(result['correlation_id'])}"
        " ON CONFLICT ON CONSTRAINT delivery_attempt_command_position_uq DO NOTHING;")


def _emit_emulator_audit(w: SqlWriter, seed: int, base_time: datetime, owner_ref: str,
                         plans: list) -> None:
    preset_timeline = [
        ("NORMAL", "UNAVAILABLE", 200),
        ("UNAVAILABLE", "NORMAL", 130),
        ("NORMAL", "MANUAL_RESULT_DELIVERY", 96),
        ("MANUAL_RESULT_DELIVERY", "NORMAL", 60),
        ("NORMAL", "EXECUTION_FAILURE", 55),
        ("EXECUTION_FAILURE", "NORMAL", 40),
        ("NORMAL", "PERMANENT_CONTENT_REJECTION", 33),
        ("PERMANENT_CONTENT_REJECTION", "NORMAL", 27),
        ("NORMAL", "LOST_RESPONSE_AFTER_EXECUTION", 20),
        ("LOST_RESPONSE_AFTER_EXECUTION", "NORMAL", 12),
    ]
    for preset_from, preset_to, hours_back in preset_timeline:
        at = base_time - timedelta(hours=hours_back)
        w.line(
            "INSERT INTO external_audit (occurred_at, action, actor_kind, actor_owner_account_id,"
            " preset_at_action, preset_to)"
            f" SELECT {sql_literal(at)}, 'SCENARIO_CHANGED', 'USER', {owner_ref},"
            f" {sql_literal(preset_from)}, {sql_literal(preset_to)}"
            " WHERE NOT EXISTS (SELECT 1 FROM external_audit a"
            f" WHERE a.action = 'SCENARIO_CHANGED' AND a.occurred_at = {sql_literal(at)});")
    w.line()

    # Создание исправленных результатов владельцем.
    for plan in plans:
        for result in plan.emu_results:
            if not result["corrected"]:
                continue
            at = result["created_at"]
            seq_ref = f"(SELECT seq FROM result WHERE result_id = {sql_literal(result['result_id'])})"
            w.line(
                "INSERT INTO external_audit (occurred_at, action, actor_kind, actor_owner_account_id,"
                " preset_at_action, result_seq)"
                f" SELECT {sql_literal(at)}, 'CORRECTED_RESULT_CREATED', 'USER', {owner_ref},"
                f" 'NORMAL', {seq_ref}"
                " WHERE NOT EXISTS (SELECT 1 FROM external_audit a"
                f" WHERE a.action = 'CORRECTED_RESULT_CREATED' AND a.occurred_at = {sql_literal(at)}"
                f" AND a.result_seq = {seq_ref});")
    w.line()

    # Автоматическая доставка: фиксация во внешнем аудите (actor SYSTEM).
    # Каждый результат с delivery_mode = AUTOMATIC доставлен диспетчером,
    # включая результат с последующей намеренной повторной доставкой владельцем.
    for plan in plans:
        for result in plan.emu_results:
            if result["delivery_status"] != "DELIVERED" \
                    or result["delivery_mode"] != "AUTOMATIC":
                continue
            at = result["created_at"] + timedelta(seconds=1, milliseconds=40)
            seq_ref = f"(SELECT seq FROM result WHERE result_id = {sql_literal(result['result_id'])})"
            command_ref = (
                "SELECT c.id FROM delivery_command c"
                " WHERE c.kind = 'AUTOMATIC'"
                f" AND c.ordered_result_ids @> jsonb_build_array({sql_literal(str(result['result_id']))}) LIMIT 1")
            details = json.dumps({"resultSeq": result["planned_seq"]}, separators=(",", ":"))
            w.line(
                "INSERT INTO external_audit (occurred_at, action, actor_kind, actor_owner_account_id,"
                " preset_at_action, result_seq, delivery_command_id, details)"
                f" SELECT {sql_literal(at)}, 'RESULT_DELIVERED', 'SYSTEM', NULL,"
                f" {sql_literal(result.get('preset', 'NORMAL'))}, {seq_ref}, ({command_ref}),"
                f" {json_literal(details)}"
                " WHERE NOT EXISTS (SELECT 1 FROM external_audit a"
                f" WHERE a.action = 'RESULT_DELIVERED' AND a.occurred_at = {sql_literal(at)}"
                f" AND a.result_seq = {seq_ref});")
    w.line()

    # Ручные команды: одна запись RESULTS_RELEASED на команду владельца.
    _automatic, _manual, _auto_batches, man_batches = delivery_batches(plans)
    for batch in man_batches:
        released = max(entry[2] for entry in batch)
        preset = batch[0][3]
        ids = [str(entry[1]["result_id"]) for entry in batch]
        ids_json = json.dumps(ids, separators=(",", ":"))
        command_ref = (
            "SELECT c.id FROM delivery_command c"
            " WHERE c.kind = 'MANUAL'"
            f" AND c.created_at = {sql_literal(released)}"
            f" AND c.ordered_result_ids = {json_literal(ids_json)} LIMIT 1")
        details = json.dumps({"resultIds": ids}, separators=(",", ":"))
        w.line(
            "INSERT INTO external_audit (occurred_at, action, actor_kind, actor_owner_account_id,"
            " preset_at_action, delivery_command_id, details)"
            f" SELECT {sql_literal(released)}, 'RESULTS_RELEASED', 'USER', {owner_ref},"
            f" {sql_literal(preset)}, ({command_ref}), {json_literal(details)}"
            " WHERE NOT EXISTS (SELECT 1 FROM external_audit a"
            f" WHERE a.action = 'RESULTS_RELEASED' AND a.occurred_at = {sql_literal(released)}"
            f" AND a.delivery_command_id = ({command_ref}));")
    w.line()


def _emit_emulator_keys(w: SqlWriter, plans: list, owner_ref: str) -> None:
    """Идемпотентные ключи владельца: создание исправленных результатов."""
    for plan in plans:
        for result in plan.emu_results:
            if not result.get("idempotency_key"):
                continue
            snapshot = json.dumps({
                "resultId": str(result["result_id"]),
                "businessTaskId": str(plan.business_task_id),
                "outcome": result["outcome"],
                "source": "CORRECTED",
                "occurredAt": fmt_ts(result["occurred_at"]),
                "seq": result["planned_seq"],
            }, ensure_ascii=False, separators=(",", ":"))
            seq_ref = f"(SELECT seq FROM result WHERE result_id = {sql_literal(result['result_id'])})"
            w.line(
                "INSERT INTO idempotency_key (endpoint, key, owner_account_id, request_hash,"
                " response_snapshot, created_result_seq, created_command_id, created_at)"
                f" SELECT 'RESULT_CREATE', {sql_literal(str(result['idempotency_key']))}, {owner_ref},"
                f" {sql_literal(hashlib.sha256(snapshot.encode('utf-8')).hexdigest())},"
                f" {json_literal(snapshot)}, {seq_ref}, NULL, {sql_literal(result['created_at'])}"
                " ON CONFLICT ON CONSTRAINT idempotency_key_endpoint_owner_key_uq DO NOTHING;")
    w.line()


# ---------------------------------------------------------------------------
# Канонический план/манифест
# ---------------------------------------------------------------------------

def build_canonical(plans: list, seed: int) -> dict:
    category_counts = {}
    for plan in plans:
        category_counts[plan.category] = category_counts.get(plan.category, 0) + 1

    def digest(values) -> str:
        material = "\n".join(str(v) for v in sorted(values))
        return "sha256:" + hashlib.sha256(material.encode("utf-8")).hexdigest()

    task_ids = [str(p.business_task_id) for p in plans]
    operation_ids = [str(op.operation_id) for p in plans for op in p.operations]
    result_ids = [str(r["result_id"]) for p in plans for r in p.emu_results]
    receipts = [(str(p.business_task_id), r.receive_sequence, str(r.result_id), r.outcome)
                for p in plans for r in p.receipts]

    canonical = {
        "datasetVersion": DATASET_VERSION,
        "seed": seed,
        "sourceTaskCount": len(plans),
        "categoryDistribution": dict(CATEGORIES),
        "categoryCounts": category_counts,
        "loadUsers": {
            "initiators": [login for login, _ in LOAD_INITIATORS],
            "operators": [login for login, _ in LOAD_OPERATORS],
            "managers": [login for login, _ in LOAD_MANAGERS],
        },
        "counts": {
            "main": {
                "tasks": len(plans),
                "creationKeys": len(plans),
                "deliveryQueue": len(plans),
                "deliveryOperations": len(operation_ids),
                "receivedResults": len(receipts),
                "manualClosures": sum(1 for p in plans if p.closure),
                "correctedCopies": sum(1 for p in plans if p.origin_index is not None),
                "actualSuccessReportRows": sum(
                    1 for p in plans
                    if p.receipts and max(p.receipts, key=lambda r: r.receive_sequence).outcome == "SUCCESS"),
                "inboundErrors": 24,
            },
            "emulator": {
                "externalTasks": sum(1 for p in plans if p.emu_status is not None),
                "incomingOperations": len(operation_ids),
                "executions": sum(1 for p in plans if p.emu_execution),
                "results": len(result_ids),
                "correctedResults": sum(
                    1 for p in plans for r in p.emu_results if r["origin"] == "CORRECTED"),
                "deliveredResults": sum(
                    1 for p in plans for r in p.emu_results
                    if r["delivery_status"] == "DELIVERED"),
            },
        },
        "hashes": {
            "taskIds": digest(task_ids),
            "operationIds": digest(operation_ids),
            "resultIds": digest(result_ids),
            "receipts": digest("|".join(map(str, row)) for row in receipts),
        },
    }
    material = json.dumps(canonical, ensure_ascii=False, sort_keys=True)
    canonical["contentHash"] = "sha256:" + hashlib.sha256(material.encode("utf-8")).hexdigest()
    return canonical


def parse_base_time(raw: str | None) -> datetime:
    if not raw:
        return datetime.now(timezone.utc)
    return datetime.fromisoformat(raw.replace("Z", "+00:00")).astimezone(timezone.utc)


def generate(seed: int, base_time: datetime) -> tuple:
    """Полный цикл: план + SQL основной БД + SQL эмулятора + канонический манифест."""
    plans, inbound = build_plans(seed, base_time)
    if len(plans) != SOURCE_TASK_COUNT:
        raise AssertionError(f"ожидалось {SOURCE_TASK_COUNT} заданий, получено {len(plans)}")
    max_external_seq = sum(len(p.emu_results) for p in plans)
    main_sql = emit_main_sql(plans, inbound, seed, base_time, max_external_seq)
    emulator_sql = emit_emulator_sql(plans, seed, base_time)
    canonical = build_canonical(plans, seed)
    return plans, inbound, main_sql, emulator_sql, canonical


def main() -> None:
    parser = argparse.ArgumentParser(description="Генератор демонстрационного датасета Secreate")
    parser.add_argument("--seed", type=int, default=DEFAULT_SEED)
    parser.add_argument("--base-time", default=None,
                        help="якорь времени ISO-8601 (по умолчанию текущее UTC)")
    parser.add_argument("--out-main", required=True, help="файл SQL основной БД")
    parser.add_argument("--out-emulator", required=True, help="файл SQL БД эмулятора")
    parser.add_argument("--plan", required=True, help="файл канонического плана (JSON)")
    args = parser.parse_args()

    base_time = parse_base_time(args.base_time)
    _plans, _inbound, main_sql, emulator_sql, canonical = generate(args.seed, base_time)

    with open(args.out_main, "w", encoding="utf-8") as handle:
        handle.write(main_sql)
    with open(args.out_emulator, "w", encoding="utf-8") as handle:
        handle.write(emulator_sql)
    with open(args.plan, "w", encoding="utf-8") as handle:
        json.dump({"canonical": canonical}, handle, ensure_ascii=False, indent=2, sort_keys=True)

    print(f"dataset v{DATASET_VERSION} seed={args.seed} tasks={len(_plans)}")
    print(f"main SQL: {args.out_main} ({len(main_sql)} bytes)")
    print(f"emulator SQL: {args.out_emulator} ({len(emulator_sql)} bytes)")
    print(f"contentHash: {canonical['contentHash']}")


if __name__ == "__main__":
    main()
