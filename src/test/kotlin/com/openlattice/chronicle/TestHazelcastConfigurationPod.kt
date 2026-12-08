package com.openlattice.chronicle

import com.geekbeast.rhizome.configuration.RhizomeConfiguration
import com.geekbeast.rhizome.pods.hazelcast.RegistryBasedHazelcastInstanceConfigurationPod
import com.hazelcast.config.Config
import com.hazelcast.core.HazelcastInstance
import com.openlattice.chronicle.hazelcast.HazelcastClient
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.config.BeanPostProcessor
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

@Configuration
open class TestHazelcastConfigurationPod : RegistryBasedHazelcastInstanceConfigurationPod() {
    override fun getHazelcastServerConfiguration(): Config? = super.getHazelcastServerConfiguration()?.apply {
        // Use the same IPv4 loopback address as the IDS client's seed.
        setProperty("hazelcast.socket.server.bind.any", "false")
        networkConfig.isPortAutoIncrement = false
        networkConfig.join.tcpIpConfig.isEnabled = false
        networkConfig.join.autoDetectionConfig.isEnabled = false
    }

    companion object {
        @Bean
        @JvmStatic
        fun testIdsClientAddress(configuration: ObjectProvider<RhizomeConfiguration>): BeanPostProcessor =
            object : BeanPostProcessor {
                override fun postProcessAfterInitialization(bean: Any, beanName: String): Any {
                    if (beanName == "hazelcastInstance" && bean is HazelcastInstance) {
                        // Rhizome constructs the IDS client after the member binds its port.
                        val ids = configuration.getObject().hazelcastClients.orElseThrow().getValue(HazelcastClient.IDS.name)
                        ids.hazelcastSeedNodes.add("127.0.0.1:${bean.cluster.localMember.address.port}")
                    }
                    return bean
                }
            }
    }
}
