package com.attendance.repository;

import com.attendance.entity.Employee;
import com.attendance.entity.FaceMatchRecord;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.test.context.ActiveProfiles;

import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;

@DataJpaTest
@ActiveProfiles("test")
class FaceMatchRecordRepositoryKurdishSearchTest {

    @Autowired
    private FaceMatchRecordRepository matchRepository;

    @Autowired
    private EmployeeRepository employeeRepository;

    @Test
    void searchFindsCurrentEnglishAndKurdishNamesThroughEitherEmployeeLink() {
        Employee linked = employeeRepository.save(Employee.builder()
                .employeeId("DB-LINK")
                .fullName("Current Linked")
                .fullNameKurdish("عونی حمد علی")
                .isActive(true)
                .build());
        employeeRepository.save(Employee.builder()
                .employeeId("CERT-LINK")
                .fullName("Current Certificate")
                .fullNameKurdish("سارا ئەحمەد")
                .isActive(true)
                .build());

        LocalDateTime now = LocalDateTime.now();
        matchRepository.save(FaceMatchRecord.builder()
                .matchKey("linked")
                .employeeId(linked.getId())
                .certificateNumber("RAW-1")
                .personName("Old linked camera name")
                .status(FaceMatchRecord.MatchStatus.NEW)
                .matchTime(now)
                .build());
        matchRepository.save(FaceMatchRecord.builder()
                .matchKey("certificate")
                .certificateNumber("CERT-LINK")
                .personName("Old certificate camera name")
                .status(FaceMatchRecord.MatchStatus.NEW)
                .matchTime(now.minusSeconds(1))
                .build());
        matchRepository.save(FaceMatchRecord.builder()
                .matchKey("unrelated")
                .certificateNumber("NONE")
                .personName("Unrelated person")
                .status(FaceMatchRecord.MatchStatus.NEW)
                .matchTime(now.minusSeconds(2))
                .build());
        matchRepository.flush();

        assertThat(search("عونی", 10).getContent())
                .extracting(FaceMatchRecord::getMatchKey).containsExactly("linked");
        assertThat(search("سارا", 10).getContent())
                .extracting(FaceMatchRecord::getMatchKey).containsExactly("certificate");
        assertThat(search("old linked", 10).getContent())
                .extracting(FaceMatchRecord::getMatchKey).containsExactly("linked");
        assertThat(search("cert-link", 10).getContent())
                .extracting(FaceMatchRecord::getMatchKey).containsExactly("certificate");

        Page<FaceMatchRecord> firstPage = search("current", 1);
        assertThat(firstPage.getTotalElements()).isEqualTo(2);
        assertThat(firstPage.getTotalPages()).isEqualTo(2);
        assertThat(firstPage.getContent())
                .extracting(FaceMatchRecord::getMatchKey).containsExactly("linked");
    }

    private Page<FaceMatchRecord> search(String query, int pageSize) {
        return matchRepository.search(null, null, null, null, null, null,
                "%" + query + "%", PageRequest.of(0, pageSize));
    }
}
