package dev.locus.feature.chat

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/** Prices in dollars, pesos and reais are said (#863); passwords shaped like them are not. All values made up. */
class SpeechPricesTest {

    private fun clean(text: String) = SpeechSecrets.clean(text)

    private fun assertSaid(texts: List<String>) {
        for (text in texts) assertEquals(text, clean(text), text)
    }

    @Test
    fun `prices are said in English`() {
        assertSaid(
            listOf(
                "The plan costs US$450 a month.", "It's HK$500 in Hong Kong and S$1200 in Singapore.", "That's A$300, NZ$80 or C$99.",
                "The fee is 450\$US.", "They quoted 1500\$CAD for the year.", "Prices run US$450~500.", "Prices run US$450~US$500.",
                "Pay ~US$450 now.", "It's US$450/user/month.", "Either US$450/R$2400, same thing.", "Revenue hit US$5B, up from US$2bn.",
                "Seed round: US$3M.", "A budget of US$450k.", "Rent is CA$1800, about NT$3000 a day.", "It is USD$450 exactly.",
                "Write it as us$450 or r$1500.", "Total (US$450).", "[US$450~500]", "\"US$450\"", "It costs US$1,500.", "It costs US$1.5B.",
                "It costs US$ 450.", "It costs €450, £1500 or ¥5000.", "It costs 450€ or 1.500,00 €.", "It costs $450.",
            ),
        )
    }

    @Test
    fun `prices are said in Spanish`() {
        assertSaid(
            listOf(
                "El plan cuesta US$450 al mes.", "Cuesta 1500\$MXN por usuario.", "Son MX$1500 o MEX$1500.", "Pagas COL$50000 o RD$2500.",
                "El rango es US$450~500.", "Cuesta R$1500/mes.", "Cuesta 1.500 € al año.", "Cuesta US$1.500,00.", "Hay ~US$450 de margen.",
                "Pagamos AR$3mil (más o menos).", "¿Cuesta US$450?", "Cuesta MX$ 1500.",
            ),
        )
    }

    @Test
    fun `prices are said in Portuguese`() {
        assertSaid(
            listOf(
                "O plano custa R$1500/mês.", "Custa R$1.500,00 por mês.", "Custa R$ 1500.", "Entre R$1500 e R$2400.", "Custa R$3mi.",
                "O valor é R$1500~2000.", "Custa BRL$1500 ou 1500\$BR.", "Custa US$450/R$2400.", "Custa €450, não £450.",
                "Custa (R$1500/mês).", "Custa R$450/usuário/mês.",
            ),
        )
    }

    @Test
    fun `prices are said against Chinese text`() {
        assertSaid(
            listOf(
                "每月US$450。", "价格是R$1500，很便宜。", "费用约HK$500（含税）。", "价格在US$450~500之间。", "大约¥5000或€450。",
                "总价US$1,500。", "预算是US$5B。", "按人计费US$450/user。",
            ),
        )
    }

    @Test
    fun `password shapes with a dollar stay hidden`() {
        val hidden = listOf("Summer\$2024", "dragon\$99x", "XY\$1234", "US\$450x9", "US\$0450")
        for (secret in hidden) {
            for (text in listOf("Use $secret now.", "Usa $secret ahora.", "Use $secret agora.", "请使用$secret。")) {
                val out = clean(text)
                assertFalse(secret in out, text)
                assertFalse(secret.takeLast(3) in out, text)
            }
        }
    }

    @Test
    fun `a price joined to a name or after a flag stays hidden`() {
        for (secret in listOf("admin:US\$4500", "-pS\$4500", "x=R\$1500")) {
            for (text in listOf("Run $secret now.", "Ejecuta $secret ahora.", "Rode $secret agora.", "运行$secret。")) {
                assertFalse("4500" in clean(text) || "1500" in clean(text), text)
            }
        }
    }

    @Test
    fun `a price after a credential's name stays hidden`() {
        val named = listOf(
            "The password is US\$4500" to "4500", "La contraseña es R\$1500" to "1500", "A senha é R\$1500" to "1500", "密码是US\$4500" to "4500",
            "the PIN is 4096" to "4096", "Your code is 482913" to "482913", "el código de verificación es 482913" to "482913",
            "o código de verificação é 482913" to "482913", "验证码是482913" to "482913",
        )
        for ((text, value) in named) assertFalse(value in clean(text), text)
    }
}
