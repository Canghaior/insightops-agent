package example;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@SpringBootApplication
@RestController
public class Orders {
    private final JdbcTemplate db;

    public Orders(JdbcTemplate db) {
        this.db = db;
    }

    public static void main(String[] args) {
        SpringApplication.run(Orders.class, args);
    }

    @GetMapping("/health")
    public String health() {
        return "ok";
    }

    @GetMapping("/api/count")
    public int count() {
        return db.queryForObject("select count(*) from orders", Integer.class);
    }

    @Transactional
    @PostMapping("/api/orders")
    @ResponseStatus(HttpStatus.CREATED)
    public void save(@RequestParam("units") int units) {
        db.update("insert into orders(units) values (?)", units);
        if (units > 10) {
            throw new ResponseStatusException(HttpStatus.CONFLICT);
        }
    }
}
