/* 2025 */
package com.fronzec.frbatchservice.batchjobs.job1.step1;

import com.fronzec.frbatchservice.batchjobs.job1.Person;
import org.springframework.batch.core.configuration.annotation.StepScope;
import org.springframework.batch.infrastructure.item.file.FlatFileItemReader;
import org.springframework.batch.infrastructure.item.file.builder.FlatFileItemReaderBuilder;
import org.springframework.batch.infrastructure.item.file.mapping.BeanWrapperFieldSetMapper;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ClassPathResource;

@Configuration
public class CsvReader {

    /**
     * Configures a FlatFileItemReader that reads CSV records from the classpath resource "sample-persons-1k.csv"
     * and maps each record to a Person instance.
     *
     * @return a FlatFileItemReader that parses delimited records with fields `firstName`, `lastName`, `email`, and `profession`
     *         and maps them to Person objects
     */
    @StepScope
    @Bean
    public FlatFileItemReader<Person> readerPersons() {
        return new FlatFileItemReaderBuilder<Person>()
                .name("personsItemReader")
                .resource(new ClassPathResource("sample-persons-1k.csv"))
                .delimited()
                .names("firstName", "lastName", "email", "profession")
                .fieldSetMapper(new BeanWrapperFieldSetMapper<>() {
                    {
                        setTargetType(Person.class);
                    }
                })
                .build();
    }
}
