package com.secreate.emulator.management.scenario;

import com.secreate.emulator.faults.ScenarioPreset;
import com.secreate.emulator.management.auth.OwnerAccount;
import com.secreate.emulator.management.auth.OwnerAccountRepository;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Смена глобального пресета поведения по PUT /management/api/scenario.
 *
 * Обновляется только singleton-строка scenario_state (блокировка строки
 * сериализует параллельные смены и сохраняет порядок записей аудита); каждая
 * успешная смена дублируется во внешнем аудите SCENARIO_CHANGED с автором —
 * текущим владельцем, прежним и новым пресетом. Прошлые операции, исполнения,
 * результаты и доставки не редактируются (снапшоты пресетов в журналах), уже
 * запланированные события (SCHEDULED_DELAY, HELD, ручные доставки) не
 * отменяются — состояние переживает перезапуск эмулятора.
 */
@Service
public class ScenarioChangeService {

    private static final String ACTION_SCENARIO_CHANGED = "SCENARIO_CHANGED";
    private static final String ACTOR_KIND_USER = "USER";

    private final JdbcTemplate jdbcTemplate;
    private final OwnerAccountRepository ownerAccountRepository;

    public ScenarioChangeService(JdbcTemplate jdbcTemplate, OwnerAccountRepository ownerAccountRepository) {
        this.jdbcTemplate = jdbcTemplate;
        this.ownerAccountRepository = ownerAccountRepository;
    }

    @Transactional
    public void change(ScenarioPreset preset, String ownerLogin) {
        OwnerAccount owner = ownerAccountRepository.findByLogin(ownerLogin)
                .orElseThrow(() -> new IllegalStateException("Учётная запись владельца не найдена: " + ownerLogin));
        String previousPreset = jdbcTemplate.queryForObject(
                "SELECT active_preset FROM scenario_state WHERE id = 1 FOR UPDATE", String.class);
        jdbcTemplate.update("""
                        UPDATE scenario_state
                        SET active_preset = ?, updated_at = now(), updated_by_owner_account_id = ?
                        WHERE id = 1
                        """,
                preset.name(), owner.id());
        jdbcTemplate.update("""
                        INSERT INTO external_audit (occurred_at, action, actor_kind, actor_owner_account_id,
                                                    preset_at_action, preset_to)
                        VALUES (now(), ?, ?, ?, ?, ?)
                        """,
                ACTION_SCENARIO_CHANGED, ACTOR_KIND_USER, owner.id(), previousPreset, preset.name());
    }
}
