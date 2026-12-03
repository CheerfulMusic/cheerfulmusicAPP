import { selectableCreditPack, type CreditPack, type PaymentCurrency, type StripePaymentMethod, type StripePaymentMethodId } from './stripe-payment-methods'

export type PaymentChoice = 'paypal' | StripePaymentMethodId

// Only the current digit and its carry enter JS number arithmetic. This also works
// on the supported iOS 12 webview, which does not implement BigInt.
function addRemainder(cents: string, carry: number) {
  const digits = cents.split('')
  for (let i = digits.length - 1; i >= 0 && carry > 0; i--) {
    const sum = Number(digits[i]) + carry
    digits[i] = String(sum % 10)
    carry = Math.floor(sum / 10)
  }
  return (carry ? String(carry) : '') + digits.join('')
}

export function exceedsCustomPaymentLimit(cents: string, channelMaxCents?: number | string) {
  if (channelMaxCents == null) return false
  if (typeof channelMaxCents === 'number' && !Number.isSafeInteger(channelMaxCents)) return true
  const max = String(channelMaxCents)
  if (!/^[1-9]\d*$/.test(max)) return true
  return cents.length > max.length || (cents.length === max.length && cents > max)
}

/** The order SKU binds this exact number of cents and the v1 conversion rule. */
export function customMemberPack(input: string, method: PaymentChoice, remainder = 0) {
  if (!Number.isInteger(remainder) || remainder < 0 || remainder >= 13) return undefined
  const match = /^(0|[1-9]\d{0,15})(?:\.(\d{1,2}))?$/.exec(input.trim())
  if (!match) return undefined
  const fraction = (match[2] ?? '').padEnd(2, '0')
  if (match[1] === '0') return undefined
  const cents = match[1]! + fraction
  let credits = '', remainingCents = 0
  for (const digit of addRemainder(cents,remainder)) {
    const dividend = remainingCents * 10 + Number(digit)
    credits += String(Math.floor(dividend / 13))
    remainingCents = dividend % 13
  }
  return {
    cents,
    id: `member-pack-v1-${cents}-r${remainder}-USD${method === 'wechat_pay' ? '-wechat_pay' : ''}`,
    amount: match[1] + '.' + fraction,
    credits: credits.replace(/^0+/, ''),
    remainingCents,
  }
}
export type PaymentEnvironment = { appleFlow: 'device' | 'mac' | 'scan' | 'other'; nativeApplePay: boolean; inWeChat: boolean }
type BrowserSignals = { userAgent?: string; platform?: string; maxTouchPoints?: number; canMakePayments?: boolean }

/** Environment hints guide the UI; Stripe still decides whether a wallet can pay. */
export function paymentEnvironment(signals: BrowserSignals): PaymentEnvironment {
  const agent = signals.userAgent ?? ''
  const ios = /iPhone|iPad|iPod/i.test(agent) || (signals.platform === 'MacIntel' && (signals.maxTouchPoints ?? 0) > 1)
  const safari = /Safari/i.test(agent) && !/Chrome|Chromium|CriOS|FxiOS|Edg|OPR|MicroMessenger/i.test(agent)
  const mac = !ios && /Macintosh|Mac OS X/i.test(agent) && safari
  const desktop = !ios && !/Android|Mobile/i.test(agent) && /Macintosh|Windows|X11|Linux/i.test(agent)
  const appleFlow = ios ? 'device' : mac ? 'mac' : desktop ? 'scan' : 'other'
  return { appleFlow, nativeApplePay: (ios || mac) && signals.canMakePayments === true, inWeChat: /MicroMessenger/i.test(agent) }
}

export function currentPaymentEnvironment(): PaymentEnvironment {
  let canMakePayments = false
  try {
    const browser = window as Window & { ApplePaySession?: { canMakePayments(): boolean } }
    canMakePayments = browser.ApplePaySession?.canMakePayments() === true
  } catch { /* Wallet queries may be disabled by the browser. */ }
  return paymentEnvironment({
    userAgent: typeof navigator === 'undefined' ? '' : navigator.userAgent,
    platform: typeof navigator === 'undefined' ? '' : navigator.platform,
    maxTouchPoints: typeof navigator === 'undefined' ? 0 : navigator.maxTouchPoints,
    canMakePayments,
  })
}

export function recommendedPayment(environment: PaymentEnvironment, methods: StripePaymentMethod[], paypal: boolean, paypalPackages: CreditPack[]): PaymentChoice | undefined {
  const available = (id: StripePaymentMethodId) => methods.some(method => method.id === id && method.enabled && method.packages.some(pack => selectableCreditPack(pack)))
  if (environment.inWeChat && available('wechat_pay')) return 'wechat_pay'
  if (environment.nativeApplePay && available('apple_pay')) return 'apple_pay'
  if (available('card')) return 'card'
  if (paypal && paypalPackages.some(pack => selectableCreditPack(pack))) return 'paypal'
  if (available('wechat_pay')) return 'wechat_pay'
  if (available('apple_pay')) return 'apple_pay'
  return undefined
}

export function applePayGuidance(environment: PaymentEnvironment, english: boolean) {
  if (environment.appleFlow === 'device') return {
    title: english ? 'Confirm on this iPhone or iPad' : '在当前 iPhone 或 iPad 上确认',
    detail: english ? 'Choose Apple Pay at checkout, then confirm with Face ID, Touch ID or your passcode.' : '在收银台选择 Apple Pay，再使用 Face ID、Touch ID 或设备密码确认。',
    scan: false,
  }
  if (environment.appleFlow === 'mac') return {
    title: english ? 'Confirm on your Mac or a nearby Apple device' : '在 Mac 或附近的苹果设备上确认',
    detail: english ? 'Eligible Safari setups can use Touch ID or a nearby iPhone or Apple Watch. Checkout will check availability.' : '支持的 Safari 和钱包可使用 Touch ID，或在附近的 iPhone、Apple Watch 上确认，具体以收银台显示为准。',
    scan: false,
  }
  if (environment.appleFlow === 'scan') return {
    title: english ? 'Have your iPhone or iPad ready to scan' : '这台电脑付款需要 iPhone 或 iPad 扫码',
    detail: english ? 'Use the built-in Camera app, not a QR scanner in another app. Requires iOS 18 or iPadOS 18 or later.' : '请使用设备自带的“相机”扫码，不要使用微信扫一扫；需要 iOS 18 或 iPadOS 18 及以上版本。',
    scan: true,
  }
  return {
    title: english ? 'Apple Pay needs a supported Apple device' : 'Apple Pay 需要支持的苹果设备',
    detail: english ? 'Checkout checks your device and wallet. You can also choose card payment or another available method.' : '收银台会检查设备和钱包；也可选择银行卡或其他已开通的支付方式。',
    scan: false,
  }
}

export type RechargePreference = { method: PaymentChoice; currency: PaymentCurrency; credits: number }
const preferenceKey = (owner: string) => 'qingfeng.rechargeSelection.' + owner
const choices: PaymentChoice[] = ['paypal', 'card', 'apple_pay', 'wechat_pay']
const currencies: PaymentCurrency[] = ['USD', 'CNY', 'GBP']
const tiers = [35, 100, 300, 700]

export function readRechargePreference(storage: Pick<Storage, 'getItem'>, owner: string): RechargePreference | undefined {
  if (!owner) return undefined
  try {
    const value = JSON.parse(storage.getItem(preferenceKey(owner)) ?? 'null')
    if (value?.version === 1 && choices.includes(value.method) && currencies.includes(value.currency) && tiers.includes(value.credits))
      return { method: value.method, currency: value.currency, credits: value.credits }
  } catch { /* A saved selection is optional, including in private browsing. */ }
  return undefined
}

export function saveRechargePreference(storage: Pick<Storage, 'setItem'>, owner: string, value: RechargePreference) {
  if (!owner || !choices.includes(value.method) || !currencies.includes(value.currency) || !tiers.includes(value.credits)) return
  try { storage.setItem(preferenceKey(owner), JSON.stringify({ version: 1, ...value })) } catch { /* Keep payment usable without storage. */ }
}
