# 도서 통합 검색 FULLTEXT 누락 수정

> 작성일: 2026-12-17

## 문제

통합 검색(ALL)은 FULLTEXT로 후보를 좁힌 뒤 LIKE로 최종 일치를 판단한다. 그런데 운영 데이터(`book_origin` 1,193,984건)에서 무작위 검색어 208개를 비교한 결과, 105개에서 FULLTEXT를 거친 결과가 LIKE 결과보다 적거나 0건이었다.

| 원인 | 예시 (LIKE → 수정 전) |
|---|---|
| 기본 불용어(`a`, `i` 등)를 포함한 ngram 토큰이 색인에서 빠짐 | java 148건 → 0건, data 114건 → 0건 |
| 키워드 전체를 하나의 구문(`+"나는 왜"`)으로 검색해, 한 글자 단어나 문장부호가 있으면 일치하지 않음 | 나는 왜 623건 → 0건, c++ 192건 → 0건 |
| `author_norm`이 빈 문자열(`''`)인 행에서 뒤 컬럼(출판사)의 구문 검색 실패 | 1세기 5,490건 → 5,488건 |

## 수정

1. 검색어 변환(코드 반영): 문자·숫자가 아닌 글자로 키워드를 나누고 2글자 이상 조각만 각각 `+"조각"`으로 건다. 쓸 조각이 없으면 LIKE만 쓴다.
2. 불용어 끄기(운영 DB 작업 필요): `innodb_ft_enable_stopword=OFF`로 서버를 띄우고 FULLTEXT 인덱스를 다시 만든다. 테스트 컨테이너도 같은 설정으로 띄운다.
3. 빈 문자열 정리(운영 DB 작업 및 크롤러 수정 필요): 정규화 값이 비어 있으면 `''` 대신 NULL로 저장한다.

## 운영 반영 절차

서버의 `docker-compose.yml`에서 mysql 서비스에 옵션을 추가한다.

```yaml
  mysql:
    command: ["mysqld", "--innodb-ft-enable-stopword=OFF"]
```

mysql 컨테이너를 다시 띄운 뒤 설정을 확인하고 인덱스를 다시 만든다. 측정 환경(119만 건, Apple M1)에서 인덱스 재생성은 43초 걸렸다. 인덱스를 지운 뒤 다시 만들 때까지 통합 검색은 전체 스캔으로 동작한다.

```sql
SELECT @@innodb_ft_enable_stopword;  -- 0 이어야 함

ALTER TABLE book_origin DROP INDEX ft_book_origin_search;
ALTER TABLE book_origin
    ADD FULLTEXT INDEX ft_book_origin_search (title_norm, author_norm, publisher_norm) WITH PARSER ngram;
```

빈 문자열을 NULL로 바꾼다. 2026-09-01 덤프 기준 `author_norm` 2,349건, `publisher_norm` 140,349건이며 측정 환경에서 8초 걸렸다. 크롤러가 다시 `''`를 쓰지 않도록 크롤러 수정과 함께 반영한다.

```sql
UPDATE book_origin SET author_norm = NULL WHERE author_norm = '';
UPDATE book_origin SET publisher_norm = NULL WHERE publisher_norm = '';
```

## 검증 결과

운영 덤프(2026-09-01)를 MySQL 8.0.42 컨테이너에 적재해 측정했다. 세 가지를 모두 적용한 뒤 무작위 검색어 208개씩 두 번(시드 42, 7) 비교한 결과, LIKE와 결과 건수가 모두 같았다(수정 전 불일치 103개, 99개).

| 검색어 | 결과 건수 | LIKE만 | 수정 후 |
|---|---:|---:|---:|
| 미움받을 | 21 | 1,991ms | 0.7ms |
| 정석 | 1,401 | 1,974ms | 8.7ms |
| 사랑 | 15,796 | 1,995ms | 89.7ms |
| 나는 왜 | 623 | 1,983ms | 104.3ms |
| 총 균 쇠 | 2 | 1,927ms | 1,986ms (LIKE만 사용) |

목록 쿼리와 count 쿼리 시간의 합이며, 10회 실행의 중앙값이다. 2글자 이상 조각이 없는 검색어(한 글자, "총 균 쇠" 등)는 여전히 전체 스캔이다.
