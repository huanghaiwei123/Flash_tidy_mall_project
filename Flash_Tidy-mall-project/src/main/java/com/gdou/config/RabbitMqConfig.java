package com.gdou.config;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gdou.constant.MqConstant;
import com.gdou.mapper.MqMessageLogMapper;
import com.gdou.pojo.entity.MqMessageLog;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.amqp.core.*;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.support.converter.Jackson2JsonMessageConverter;
import org.springframework.amqp.support.converter.MessageConverter;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import javax.annotation.PostConstruct;
import java.util.Date;
import java.util.Map;
import java.util.concurrent.ThreadPoolExecutor;

@Configuration
@Slf4j
public class RabbitMqConfig  {
    @Autowired
    private MqMessageLogMapper mqMessageLogMapper;
    @Autowired
    private ObjectMapper objectMapper;
    /**
     * 订单交易处理交换机
     * @return
     */
   @Bean
    public DirectExchange orderExchange(){
       return new DirectExchange(MqConstant.MQ_ORDER_EXCHANGE);
   }

    /**
     * 订单交易处理队列
     * @return
     */
   @Bean
    public Queue orderQueue(){
       return QueueBuilder.durable(MqConstant.MQ_ORDER_Queue)
               .deadLetterExchange(MqConstant.MQ_ORDER_DEAD_EXCHANGE)
               .deadLetterRoutingKey(MqConstant.MQ_ORDER_DEAD_ROUTING_KEY)
               .build();
   }

   /**
     * 订单交易处理绑定（队列绑定到交换机，指定routing key）
     * @return
     */
    @Bean
    public Binding orderBinding() {
        return BindingBuilder.bind(orderQueue())
                .to(orderExchange())
                .with(MqConstant.MQ_ORDER_ROUTING_KEY);
    }

    /**
     * 订单交易死信交换机
     * @return
     */
    @Bean
    public DirectExchange OrderDeadExchange(){
        return new DirectExchange(MqConstant.MQ_ORDER_DEAD_EXCHANGE);
    }

    /**
     * 订单交易死信处理队列
     * @return
     */
    @Bean 
    public Queue OrderDeadQueue(){
        return QueueBuilder.durable(MqConstant.MQ_ORDER_DEAD_QUEUE).build();
    }

    /**
     * 订单交易死信队列与交换机绑定
     * @return
     */
    @Bean
    public Binding OrderDeadBinding() {
        return BindingBuilder.bind(OrderDeadQueue()).to(OrderDeadExchange()).with(MqConstant.MQ_ORDER_DEAD_ROUTING_KEY);
    }

    /**
     * 订单十五分钟取消延迟交换机
     * @return
     */
    @Bean
    public DirectExchange orderDelayCancelExchange(){
        return new DirectExchange(MqConstant.MQ_ORDER_DELAY_EXCHANGE);
    }

    /**
     * 订单延迟取消队列（带 TTL，消息过期后转发到消费队列）
     * @return
     */
    @Bean
    public Queue orderDelayCancelQueue(){
        return QueueBuilder.durable(MqConstant.MQ_ORDER_DELAY_QUEUE)
                .ttl(15 * 60 * 1000)
                .deadLetterExchange(MqConstant.MQ_ORDER_DELAY_EXCHANGE)
                .deadLetterRoutingKey(MqConstant.MQ_ORDER_DELAY_CONSUME_ROUTING_KEY)
                .build();
    }

    /**
     * 订单延迟取消绑定（发送到延迟队列）
     * @return
     */
    @Bean
    public Binding orderDelayCancelBinding() {
        return BindingBuilder.bind(orderDelayCancelQueue()).to(orderDelayCancelExchange()).with(MqConstant.MQ_ORDER_DELAY_ROUTING_KEY);
    }

    /**
     * 延迟取消消费队列（消息过期后实际消费的队列）
     */
    @Bean
    public Queue orderDelayConsumeQueue() {
        return QueueBuilder.durable(MqConstant.MQ_ORDER_DELAY_CONSUME_QUEUE).build();
    }

    /**
     * 延迟消费队列绑定（过期消息从死信交换机路由到消费队列）
     */
    @Bean
    public Binding orderDelayConsumeBinding() {
        return BindingBuilder.bind(orderDelayConsumeQueue()).to(orderDelayCancelExchange()).with(MqConstant.MQ_ORDER_DELAY_CONSUME_ROUTING_KEY);
    }


    /**
     * JSON 消息转换器：对象自动序列化为 JSON，无需实现 Serializable
     */
    @Bean
    public MessageConverter messageConverter() {
        return new Jackson2JsonMessageConverter();
    }

    /**
     *消息队列异步处理线程池
     * @return
     */
    @Bean("mq_executor")
    public ThreadPoolTaskExecutor mqExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(10);
        executor.setMaxPoolSize(12);
        executor.setQueueCapacity(200);
        executor.setThreadNamePrefix("mq-sender-");  // 底层自动用 CustomizableThreadFactory
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.CallerRunsPolicy());
        executor.initialize();
        executor.setTaskDecorator(runnable -> {
            Map<String, String> context = MDC.getCopyOfContextMap();  //取主线程MDC
            return ()->{
                try{
                    if(context!=null){
                        MDC.setContextMap(context);   //塞进子线程
                    }
                    runnable.run();
                }finally {
                    MDC.clear();   //任务结束清掉，避免线程池里的线程被污染
                }
            };
        });
        return executor;
    }

    @Bean
    public  RabbitTemplate rabbitTemplate(ConnectionFactory connectionFactory,MessageConverter messageConverter) {
        RabbitTemplate rabbitTemplate = new RabbitTemplate();
        rabbitTemplate.setConnectionFactory(connectionFactory);
        rabbitTemplate.setMessageConverter(messageConverter);
        // 手动 new 的模板不会走 Spring Boot 自动配置的 RabbitTemplateConfigurer，
        // application.yml 里的 publisher-returns 对它不生效，必须显式开启 mandatory，
        // 否则 routingKey 匹配不到队列时 broker 会静默丢弃消息，ReturnCallback 永远不会触发。
        rabbitTemplate.setMandatory(true);
        //        消息发送到交换机的确认回调
        rabbitTemplate.setConfirmCallback((correlationData, ack, cause) -> {
            if(correlationData==null){
                return;
            }
            String messageId = correlationData.getId();
            LambdaQueryWrapper<MqMessageLog> mqMessageLogLambdaQueryWrapper = new LambdaQueryWrapper<>();
            mqMessageLogLambdaQueryWrapper.eq(MqMessageLog::getMessageId, messageId);
            MqMessageLog mqMessageLog = mqMessageLogMapper.selectOne(mqMessageLogLambdaQueryWrapper);
            if(mqMessageLog==null){
                return;
            }
            if (ack) {
                // 条件更新：仅当 status=0（待发送）时才置为 1。
                // 若 returnCallback 已因路由失败把状态标记为 2，这里不能覆盖，否则补偿任务扫不到。
                LambdaUpdateWrapper<MqMessageLog> successWrapper = new LambdaUpdateWrapper<>();
                successWrapper.eq(MqMessageLog::getId, mqMessageLog.getId())
                        .eq(MqMessageLog::getStatus, 0)
                        .set(MqMessageLog::getStatus, 1)
                        .set(MqMessageLog::getUpdateTime, new Date());
                mqMessageLogMapper.update(successWrapper);
                log.info("消息发送成功，messageId={}",correlationData!=null?correlationData.getId():"null");
            }else{
                mqMessageLog.setStatus(2);
                log.warn("消息发送失败（broker 未确认），messageId={}，cause={}",correlationData!=null?correlationData.getId():"null",cause);
                mqMessageLog.setUpdateTime(new Date());
                mqMessageLogMapper.updateById(mqMessageLog);
            }
        });

//        消息路由不到队列时的回调，指的是交换机存在但是routingKey不存在的时候
//        注意：这种场景 broker 仍会给 confirm 回调返回 ack=true，所以必须在这里主动把状态标记为失败，
//        否则消息会被 confirm 误判为发送成功（status=1），补偿任务扫不到，消息静默丢失。
        rabbitTemplate.setReturnCallback((message, replyCode, replyText, exchange, routingKey) -> {
            log.warn("消息路由失败，replyCode={},replyText={},exchange={},routingKey={}",replyCode,replyText,exchange,routingKey);
            try {
                // messageId 随消息体序列化（Jackson2JsonMessageConverter），从 body 解析用于对号入座
                JsonNode body = objectMapper.readTree(message.getBody());
                JsonNode idNode = body.get("messageId");
                if (idNode == null || idNode.asText().isEmpty()) {
                    log.warn("路由失败的消息体中无 messageId，无法更新消息表状态");
                    return;
                }
                String messageId = idNode.asText();
                LambdaUpdateWrapper<MqMessageLog> failWrapper = new LambdaUpdateWrapper<>();
                failWrapper.eq(MqMessageLog::getMessageId, messageId)
                        .set(MqMessageLog::getStatus, 2)
                        .set(MqMessageLog::getUpdateTime, new Date());
                mqMessageLogMapper.update(failWrapper);
                log.warn("路由失败消息已标记为待补偿，messageId={}", messageId);
            } catch (Exception e) {
                log.error("解析路由失败消息体异常，cause={}", e.getMessage());
            }
        });
        return rabbitTemplate;
    }

}