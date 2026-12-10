package com.wuxi.ai.agent;

import dev.langchain4j.model.openai.OpenAiChatModel;
import dev.langchain4j.service.AiServices;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;

/**
 * 揭开 AiServices 的魔法：Assistant 没有实现类，为什么能调用？
 *
 * 答案：动态代理。build() 返回的不是 Assistant 的实现类实例，
 * 而是运行时用 java.lang.reflect.Proxy 生成的代理对象。
 * 每次调用 assistant.chat(...) 都会被 InvocationHandler 拦截，
 * 由它去拼 prompt、发请求、处理工具调用循环、返回文本。
 *
 * 这个类不调真实模型（只看代理结构），所以很快。
 *
 * 运行：
 *   mvn -q compile exec:java -Dexec.mainClass=com.wuxi.ai.agent.LangChain4jProxyDemo
 */
public final class LangChain4jProxyDemo {

    public static void main(String[] args) {
        // 用假的 apiKey，只 build 不发请求
        OpenAiChatModel model = OpenAiChatModel.builder()
                .baseUrl("http://127.0.0.1:1/v1")
                .apiKey("dummy")
                .modelName("dummy")
                .build();

        LangChain4jAgentDemo.Assistant assistant = AiServices.builder(
                        LangChain4jAgentDemo.Assistant.class)
                .chatModel(model)
                .build();

        Class<?> cls = assistant.getClass();
        System.out.println("==== AiServices 生成的到底是什么 ====");
        System.out.println();
        System.out.println("assistant.getClass()      = " + cls.getName());
        System.out.println("是接口吗                  = " + cls.isInterface());
        System.out.println("是动态代理吗              = " + Proxy.isProxyClass(cls));
        System.out.println("父类                      = "
                + (cls.getSuperclass() == null ? "null" : cls.getSuperclass().getName()));
        System.out.println();

        System.out.println("实现的接口:");
        for (Class<?> itf : cls.getInterfaces()) {
            System.out.println("  - " + itf.getName()
                    + (itf == LangChain4jAgentDemo.Assistant.class ? "   ← 我们的 Assistant" : ""));
        }
        System.out.println();

        if (Proxy.isProxyClass(cls)) {
            InvocationHandler handler = Proxy.getInvocationHandler(assistant);
            System.out.println("背后的 InvocationHandler = " + handler.getClass().getName());
            System.out.println();
            System.out.println("真相：调用 assistant.chat(\"...\") 时，");
            System.out.println("      Java 把这次调用交给上面这个 handler.invoke(...)，");
            System.out.println("      由它读 @SystemMessage、反射找 @Tool 方法、发 HTTP 请求、");
            System.out.println("      执行工具调用循环、最后把文本返回。");
        }

        System.out.println();
        System.out.println("所以：");
        System.out.println("  · Assistant 接口不需要实现类——代理在运行时生成");
        System.out.println("  · 我们写的「循环 + 工具调度」代码，被搬进了 handler 里");
        System.out.println("  · 代码变短，代价是看不见中间过程");
    }

    private LangChain4jProxyDemo() {
    }
}
