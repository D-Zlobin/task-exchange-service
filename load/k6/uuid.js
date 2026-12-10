// Генерация UUIDv4 для draftId и Idempotency-Key.
// k6 не имеет встроенного crypto.getRandomValues; для нагрузочного профиля
// достаточно PRNG Math.random: пространство ключей огромно, коллизии
// практически исключены, а воспроизводимость ключа не требуется — каждое
// намеренное создание задания обязано использовать НОВУЮ пару (draftId, key).

const HEX = '0123456789abcdef';

function rand4() {
  return (Math.floor(Math.random() * 0x10000) + 0x10000).toString(16).slice(1);
}

export function uuidv4() {
  return (
    rand4() +
    rand4() +
    '-' +
    rand4() +
    '-' +
    // версия 4
    '4' +
    rand4().slice(1) +
    '-' +
    // вариант 10xx
    HEX[(8 + Math.floor(Math.random() * 4)) & 0xf] +
    rand4().slice(1) +
    '-' +
    rand4() +
    rand4() +
    rand4()
  );
}

// Короткий стабильный хэш строки (FNV-1a 32bit) — для тега title_hash,
// позволяющего валидатору проверять неизменность тела повторов ключа.
export function fnv1a(str) {
  let h = 0x811c9dc5;
  for (let i = 0; i < str.length; i++) {
    h ^= str.charCodeAt(i);
    h = (h * 0x01000193) >>> 0;
  }
  return ('0000000' + h.toString(16)).slice(-8);
}
