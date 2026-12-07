import { RoutePlaceholder } from '../components/RoutePlaceholder'

export default function LoginPage() {
  return (
    <RoutePlaceholder
      title="Вход владельца"
      endpoint="POST /management/api/auth/login"
      planned="Позже здесь появится форма независимого входа по логину и паролю владельца с серверной сессией в cookie EMULATOR_OWNER_SESSION; сейчас экран не отправляет учётные данные и не создаёт сессию. Вход независим от cookie SECREATE_SESSION основного приложения: основной SPA, backend и БД для работы консоли не требуются."
    />
  )
}
